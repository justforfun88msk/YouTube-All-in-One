package main

import (
	"context"
	socks "github.com/things-go/go-socks5"
	"github.com/things-go/go-socks5/statute"
	"io"
	"net"
	"sync"
	"time"
)

func associate(d dialFunc) func(context.Context, io.Writer, *socks.Request) error {
	return func(ctx context.Context, w io.Writer, r *socks.Request) error {
		local, ok := r.LocalAddr.(*net.TCPAddr)
		if !ok {
			return socks.SendReply(w, statute.RepServerFailure, nil)
		}
		remote, ok := r.RemoteAddr.(*net.TCPAddr)
		if !ok {
			return socks.SendReply(w, statute.RepServerFailure, nil)
		}
		u, e := net.ListenUDP("udp", &net.UDPAddr{IP: local.IP})
		if e != nil {
			return socks.SendReply(w, statute.RepServerFailure, nil)
		}
		defer u.Close()
		if e = socks.SendReply(w, statute.RepSuccess, u.LocalAddr()); e != nil {
			return e
		}
		ctx, cancel := context.WithCancel(ctx)
		defer cancel()
		go func() { io.Copy(io.Discard, r.Reader); cancel(); u.Close() }()
		var mu sync.Mutex
		targets := map[string]net.Conn{}
		defer func() {
			mu.Lock()
			defer mu.Unlock()
			for _, c := range targets {
				c.Close()
			}
		}()
		var source *net.UDPAddr
		buf := make([]byte, 65535)
		for {
			count, a, e := u.ReadFromUDP(buf)
			if e != nil {
				return nil
			}
			if !a.IP.Equal(remote.IP) || (r.DestAddr.Port != 0 && a.Port != r.DestAddr.Port) {
				continue
			}
			if source != nil && a.Port != source.Port {
				continue
			}
			if count < 4 || buf[0] != 0 || buf[1] != 0 || buf[2] != 0 {
				continue
			}
			p, e := statute.ParseDatagram(buf[:count])
			if e != nil || p.DstAddr.Port == 0 {
				continue
			}
			if source == nil {
				source = a
			}
			dst := p.DstAddr.String()
			mu.Lock()
			c := targets[dst]
			full := len(targets) >= 64
			mu.Unlock()
			if c == nil {
				if full {
					continue
				}
				c, e = d(ctx, "udp", dst)
				if e != nil {
					continue
				}
				if ctx.Err() != nil {
					c.Close()
					return nil
				}
				header := p.Header()
				mu.Lock()
				targets[dst] = c
				mu.Unlock()
				go func(c net.Conn, dst string, header []byte, client *net.UDPAddr) {
					defer func() {
						c.Close()
						mu.Lock()
						if targets[dst] == c {
							delete(targets, dst)
						}
						mu.Unlock()
					}()
					reply := make([]byte, 65535)
					for {
						c.SetReadDeadline(time.Now().Add(90 * time.Second))
						n, e := c.Read(reply)
						if e != nil {
							return
						}
						if len(header)+n > 65507 {
							continue
						}
						packet := make([]byte, len(header)+n)
						copy(packet, header)
						copy(packet[len(header):], reply[:n])
						if _, e = u.WriteToUDP(packet, client); e != nil {
							return
						}
					}
				}(c, dst, header, a)
			}
			c.SetWriteDeadline(time.Now().Add(5 * time.Second))
			if _, e = c.Write(p.Data); e != nil {
				c.Close()
			}
		}
	}
}
