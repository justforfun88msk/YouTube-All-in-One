package main

import (
	"bufio"
	"context"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/device"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun/netstack"
	socks "github.com/things-go/go-socks5"
)

// Android uses ordinary unprivileged datagram sockets without a route-monitor socket.
type plainBind struct{ conn.Bind }

type config struct {
	addrs, dns []netip.Addr
	mtu        int
	uapi       string
}

var devKeys = map[string]string{
	"jc": "jc", "jmin": "jmin", "jmax": "jmax", "s1": "s1", "s2": "s2", "s3": "s3", "s4": "s4",
	"h1": "h1", "h2": "h2", "h3": "h3", "h4": "h4", "i1": "i1", "i2": "i2", "i3": "i3", "i4": "i4", "i5": "i5",
	"headerprotectionkey": "header_protection_key", "contentpaddingaddition": "content_padding_addition",
	"rekeyaftertime": "rekey_after_time", "rekeytimeout": "rekey_timeout", "rejectaftertime": "reject_after_time",
	"keepalivetimeout": "keepalive_timeout", "maxhandshakeattempts": "max_handshake_attempts",
	"randomtrailers": "random_trailers", "disablecookies": "disable_cookies", "listenport": "listen_port",
	"privatekey": "private_key",
}

func keyHex(s string) (string, error) {
	b, e := base64.StdEncoding.DecodeString(s)
	if e != nil || len(b) != 32 {
		return "", errors.New("invalid key encoding")
	}
	return hex.EncodeToString(b), nil
}
func parseConfig(r io.Reader) (config, error) {
	c := config{mtu: 1420}
	var deviceLines []string
	var peerLines [][]string
	var sect string
	var private bool
	var peerPub, peerEndpoint, peerAllowed bool
	flush := func() error {
		if sect == "peer" && (!peerPub || !peerEndpoint || !peerAllowed) {
			return errors.New("incomplete peer")
		}
		return nil
	}
	scanner := bufio.NewScanner(r)
	scanner.Buffer(make([]byte, 4096), 256*1024)
	for scanner.Scan() {
		l := strings.TrimSpace(strings.TrimPrefix(scanner.Text(), "\ufeff"))
		if l == "" || strings.HasPrefix(l, "#") || strings.HasPrefix(l, ";") {
			continue
		}
		if strings.HasPrefix(l, "[") && strings.HasSuffix(l, "]") {
			if e := flush(); e != nil {
				return c, e
			}
			sect = strings.ToLower(strings.TrimSpace(l[1 : len(l)-1]))
			switch sect {
			case "interface":
				if private || len(peerLines) > 0 {
					return c, errors.New("duplicate interface")
				}
			case "peer":
				if !private {
					return c, errors.New("peer before interface")
				}
				peerLines = append(peerLines, nil)
				peerPub, peerEndpoint, peerAllowed = false, false, false
			default:
				return c, errors.New("unsupported config section")
			}
			continue
		}
		k, v, ok := strings.Cut(l, "=")
		if !ok {
			return c, errors.New("invalid config line")
		}
		k = strings.ReplaceAll(strings.ToLower(strings.TrimSpace(k)), "_", "")
		v = strings.TrimSpace(v)
		for _, sep := range []string{" #", "\t#", " ;", "\t;"} {
			if i := strings.Index(v, sep); i >= 0 {
				v = strings.TrimSpace(v[:i])
			}
		}
		if sect == "interface" {
			switch k {
			case "address", "dns":
				for _, a := range strings.Split(v, ",") {
					a = strings.TrimSpace(a)
					if a == "" {
						continue
					}
					var ip netip.Addr
					var e error
					if k == "address" && strings.Contains(a, "/") {
						var p netip.Prefix
						p, e = netip.ParsePrefix(a)
						if e == nil {
							ip = p.Addr()
						}
					} else {
						ip, e = netip.ParseAddr(a)
					}
					if e != nil {
						return c, fmt.Errorf("invalid %s address", k)
					}
					if k == "address" {
						c.addrs = append(c.addrs, ip)
					} else {
						c.dns = append(c.dns, ip)
					}
				}
			case "mtu":
				n, e := strconv.Atoi(v)
				if e != nil || n < 576 || n > 65535 {
					return c, errors.New("invalid MTU")
				}
				c.mtu = n
			case "table", "saveconfig": // operating-system route metadata does not apply to a userspace interface
			default:
				name, ok := devKeys[k]
				if !ok {
					return c, fmt.Errorf("unsupported interface field %s", k)
				}
				if k == "privatekey" || k == "headerprotectionkey" {
					var e error
					v, e = keyHex(v)
					if e != nil {
						return c, e
					}
				}
				if k == "privatekey" {
					if private {
						return c, errors.New("duplicate private key")
					}
					private = true
				}
				if k == "randomtrailers" || k == "disablecookies" {
					switch strings.ToLower(v) {
					case "true", "1", "on", "yes":
						v = "true"
					case "false", "0", "off", "no":
						v = "false"
					default:
						return c, errors.New("invalid boolean field")
					}
				}
				deviceLines = append(deviceLines, name+"="+v)
			}
		} else if sect == "peer" {
			var lines []string
			switch k {
			case "publickey", "presharedkey":
				h, e := keyHex(v)
				if e != nil {
					return c, e
				}
				if k == "publickey" {
					if peerPub {
						return c, errors.New("duplicate public key")
					}
					peerPub = true
					lines = []string{"public_key=" + h}
				} else {
					lines = []string{"preshared_key=" + h}
				}
			case "endpoint":
				host, port, e := net.SplitHostPort(v)
				if e != nil || host == "" {
					return c, errors.New("invalid endpoint")
				}
				p, e := strconv.Atoi(port)
				if e != nil || p < 1 || p > 65535 {
					return c, errors.New("invalid endpoint port")
				}
				if _, err := netip.ParseAddr(host); err != nil {
					ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
					addresses, err := net.DefaultResolver.LookupNetIP(ctx, "ip", host)
					cancel()
					if err != nil || len(addresses) == 0 {
						return c, errors.New("VPN endpoint DNS lookup failed")
					}
					host = addresses[0].String()
				}
				lines = []string{"endpoint=" + net.JoinHostPort(host, port)}
				peerEndpoint = true
			case "allowedips":
				for _, a := range strings.Split(v, ",") {
					p, e := netip.ParsePrefix(strings.TrimSpace(a))
					if e != nil {
						return c, errors.New("invalid allowed IP")
					}
					lines = append(lines, "allowed_ip="+p.Masked().String())
					peerAllowed = true
				}
			case "persistentkeepalive":
				if strings.EqualFold(v, "off") {
					v = "0"
				}
				lines = []string{"persistent_keepalive_interval=" + v}
			default:
				return c, fmt.Errorf("unsupported peer field %s", k)
			}
			i := len(peerLines) - 1
			peerLines[i] = append(peerLines[i], lines...)
		} else {
			return c, errors.New("config field outside section")
		}
	}
	if e := scanner.Err(); e != nil {
		return c, errors.New("config read failed")
	}
	if e := flush(); e != nil {
		return c, e
	}
	if !private || len(c.addrs) == 0 || len(peerLines) == 0 {
		return c, errors.New("missing private key, address or peer")
	}
	if len(c.dns) == 0 {
		c.dns = []netip.Addr{netip.MustParseAddr("1.1.1.1"), netip.MustParseAddr("8.8.8.8")}
	}
	// UAPI starts a peer only when public_key is seen. Canonicalize ordering.
	for _, p := range peerLines {
		for _, l := range p {
			if strings.HasPrefix(l, "public_key=") {
				deviceLines = append(deviceLines, l)
				break
			}
		}
		for _, l := range p {
			if !strings.HasPrefix(l, "public_key=") {
				deviceLines = append(deviceLines, l)
			}
		}
	}
	c.uapi = strings.Join(deviceLines, "\n") + "\n"
	return c, nil
}

type dialFunc func(context.Context, string, string) (net.Conn, error)
type resolver struct{ n *netstack.Net }

func (r resolver) Resolve(ctx context.Context, host string) (context.Context, net.IP, error) {
	timeout, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	a, e := r.n.LookupContextHost(timeout, host)
	if e != nil || len(a) == 0 {
		return ctx, nil, errors.New("tunnel DNS lookup failed")
	}
	return ctx, net.ParseIP(a[0]), nil
}
func timedDial(n *netstack.Net) dialFunc {
	return func(ctx context.Context, network, addr string) (net.Conn, error) {
		ctx, cancel := context.WithTimeout(ctx, 15*time.Second)
		defer cancel()
		return n.DialContext(ctx, network, addr)
	}
}
func stripHop(h http.Header) {
	for _, s := range h.Values("Connection") {
		for _, k := range strings.Split(s, ",") {
			h.Del(strings.TrimSpace(k))
		}
	}
	for _, k := range []string{"Connection", "Proxy-Connection", "Proxy-Authenticate", "Proxy-Authorization", "Keep-Alive", "TE", "Trailer", "Transfer-Encoding", "Upgrade"} {
		h.Del(k)
	}
}
func handler(d dialFunc) http.Handler {
	transport := &http.Transport{DialContext: d, ResponseHeaderTimeout: 30 * time.Second, IdleConnTimeout: 60 * time.Second, MaxIdleConns: 32}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodConnect {
			if _, _, e := net.SplitHostPort(r.Host); e != nil {
				http.Error(w, "invalid destination", 400)
				return
			}
			target, e := d(r.Context(), "tcp", r.Host)
			if e != nil {
				http.Error(w, "tunnel connect failed", 502)
				return
			}
			defer target.Close()
			hij, ok := w.(http.Hijacker)
			if !ok {
				http.Error(w, "unsupported", 500)
				return
			}
			client, buf, e := hij.Hijack()
			if e != nil {
				return
			}
			defer client.Close()
			if _, e = buf.WriteString("HTTP/1.1 200 Connection Established\r\n\r\n"); e != nil {
				return
			}
			if e = buf.Flush(); e != nil {
				return
			}
			done := make(chan struct{}, 2)
			go func() {
				io.Copy(target, buf)
				if x, ok := target.(interface{ CloseWrite() error }); ok {
					x.CloseWrite()
				} else {
					target.Close()
				}
				done <- struct{}{}
			}()
			go func() {
				io.Copy(client, target)
				if x, ok := client.(interface{ CloseWrite() error }); ok {
					x.CloseWrite()
				}
				done <- struct{}{}
			}()
			<-done
			target.SetDeadline(time.Now().Add(5 * time.Second))
			client.SetDeadline(time.Now().Add(5 * time.Second))
			<-done
			return
		}
		if r.URL.Scheme != "http" || r.URL.Host == "" {
			http.Error(w, "absolute HTTP URL required", 400)
			return
		}
		out := r.Clone(r.Context())
		out.RequestURI = ""
		out.Header = out.Header.Clone()
		stripHop(out.Header)
		resp, e := transport.RoundTrip(out)
		if e != nil {
			http.Error(w, "tunnel request failed", 502)
			return
		}
		defer resp.Body.Close()
		stripHop(resp.Header)
		for k, vs := range resp.Header {
			for _, v := range vs {
				w.Header().Add(k, v)
			}
		}
		w.WriteHeader(resp.StatusCode)
		io.Copy(w, resp.Body)
	})
}
func loopbackListener(addr string) (net.Listener, error) {
	host, _, e := net.SplitHostPort(addr)
	if e != nil {
		return nil, e
	}
	ip := net.ParseIP(host)
	if ip == nil || !ip.IsLoopback() {
		return nil, errors.New("only loopback proxy listeners allowed")
	}
	return net.Listen("tcp", addr)
}
func run(path, httpAddr, socksAddr string) error {
	f, e := os.Open(path)
	if e != nil {
		return errors.New("cannot open config")
	}
	c, e := parseConfig(f)
	f.Close()
	if e != nil {
		return e
	}
	tun, n, e := netstack.CreateNetTUN(c.addrs, c.dns, c.mtu)
	if e != nil {
		return errors.New("netstack setup failed")
	}
	dev := device.NewDevice(tun, plainBind{conn.NewDefaultBind()}, device.NewLogger(device.LogLevelSilent, ""))
	defer dev.Close()
	if e = dev.IpcSet(c.uapi); e != nil {
		return errors.New("AWG engine rejected config")
	}
	if e = dev.Up(); e != nil {
		return errors.New("AWG engine failed to start")
	}
	hl, e := loopbackListener(httpAddr)
	if e != nil {
		return errors.New("HTTP listener failed")
	}
	defer hl.Close()
	sl, e := loopbackListener(socksAddr)
	if e != nil {
		return errors.New("SOCKS listener failed")
	}
	defer sl.Close()
	d := timedDial(n)
	srv := &http.Server{Handler: handler(d), ReadHeaderTimeout: 10 * time.Second, IdleTimeout: 60 * time.Second}
	ss := socks.NewServer(socks.WithDial(d), socks.WithResolver(resolver{n}), socks.WithRule(socks.NewPermitConnAndAss()), socks.WithAssociateHandle(associate(d)))
	errc := make(chan error, 2)
	go func() { errc <- srv.Serve(hl) }()
	go func() { errc <- ss.Serve(sl) }()
	log.Print("AWG engine started; local proxy listeners ready")
	sig := make(chan os.Signal, 1)
	signal.Notify(sig, syscall.SIGTERM, syscall.SIGINT)
	defer signal.Stop(sig)
	select {
	case <-sig:
		return nil
	case <-errc:
		return errors.New("proxy listener stopped")
	}
}
func main() {
	path := flag.String("c", "", "AWG configuration")
	h := flag.String("http", "127.0.0.1:10809", "HTTP proxy")
	s := flag.String("socks", "127.0.0.1:10808", "SOCKS proxy")
	version := flag.Bool("version", false, "version")
	flag.Parse()
	if *version {
		fmt.Println("amneziawg-go v3.1.20261221")
		return
	}
	if *path == "" {
		log.Fatal("configuration required")
	}
	if e := run(*path, *h, *s); e != nil {
		log.Fatal(e)
	}
}
