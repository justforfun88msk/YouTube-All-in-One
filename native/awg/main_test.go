package main

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/device"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun/netstack"
	"golang.org/x/net/proxy"
)

func TestConfig(t *testing.T) {
	b := base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{9}, 32))
	raw := fmt.Sprintf("[Interface]\nPrivateKey=%s\nAddress=10.14.0.2/24, fd00::2/64\nDNS=10.14.0.1\nMTU=1400\nHeaderProtectionKey=%s\nContentPaddingAddition=0-8\nRandomTrailers=off\nDisableCookies=yes\n[Peer]\nAllowedIPs=10.14.0.0/24\nEndpoint=127.0.0.1:51820\nPublicKey=%s\nPersistentKeepalive=10-20\n", b, b, b)
	c, e := parseConfig(strings.NewReader(raw))
	if e != nil {
		t.Fatal(e)
	}
	if c.mtu != 1400 || len(c.addrs) != 2 || len(c.dns) != 1 || !strings.Contains(c.uapi, "header_protection_key="+hex.EncodeToString(bytes.Repeat([]byte{9}, 32))) || !strings.Contains(c.uapi, "random_trailers=false") || !strings.Contains(c.uapi, "disable_cookies=true") || !strings.Contains(c.uapi, "persistent_keepalive_interval=10-20") {
		t.Fatal("incorrect config")
	}
	if strings.Index(c.uapi, "public_key=") > strings.Index(c.uapi, "allowed_ip=") {
		t.Fatal("peer ordering")
	}
	if _, e = parseConfig(strings.NewReader(strings.Replace(raw, "MTU=1400", "MTU=no", 1))); e == nil {
		t.Fatal("invalid MTU accepted")
	}
	if _, e = parseConfig(strings.NewReader(strings.Replace(raw, "ContentPaddingAddition=0-8", "Unknown=foo", 1))); e == nil {
		t.Fatal("unknown field ignored")
	}
}
func TestLoopbackOnly(t *testing.T) {
	if l, e := loopbackListener("0.0.0.0:0"); e == nil {
		l.Close()
		t.Fatal("public listener allowed")
	}
}
func TestAWGLocalInteroperability(t *testing.T) {
	binary := os.Getenv("AWG_TEST_BINARY")
	if binary == "" {
		t.Skip("requires built executable")
	}
	key := func(b byte) *ecdh.PrivateKey {
		k, e := ecdh.X25519().NewPrivateKey(bytes.Repeat([]byte{b}, 32))
		if e != nil {
			t.Fatal(e)
		}
		return k
	}
	cl, sv := key(23), key(41)
	hdr := bytes.Repeat([]byte{13}, 32)
	newPort := func(network string) int {
		if network == "udp" {
			u, e := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
			if e != nil {
				t.Fatal(e)
			}
			p := u.LocalAddr().(*net.UDPAddr).Port
			u.Close()
			return p
		}
		l, e := net.Listen("tcp", "127.0.0.1:0")
		if e != nil {
			t.Fatal(e)
		}
		p := l.Addr().(*net.TCPAddr).Port
		l.Close()
		return p
	}
	serverPort, httpPort, socksPort := newPort("udp"), newPort("tcp"), newPort("tcp")
	tdev, tn, e := netstack.CreateNetTUN([]netip.Addr{netip.MustParseAddr("10.55.0.1")}, nil, 1400)
	if e != nil {
		t.Fatal(e)
	}
	dev := device.NewDevice(tdev, plainBind{conn.NewDefaultBind()}, device.NewLogger(device.LogLevelSilent, ""))
	defer dev.Close()
	ipc := fmt.Sprintf("private_key=%x\nlisten_port=%d\ns1=16\ns2=16\ns3=16\ns4=16\nheader_protection_key=%x\ncontent_padding_addition=0-8\npublic_key=%x\nallowed_ip=10.55.0.2/32\n", sv.Bytes(), serverPort, hdr, cl.PublicKey().Bytes())
	if e = dev.IpcSet(ipc); e != nil {
		t.Fatal(e)
	}
	if e = dev.Up(); e != nil {
		t.Fatal(e)
	}
	httpListener, e := tn.ListenTCPAddrPort(netip.MustParseAddrPort("10.55.0.1:8080"))
	if e != nil {
		t.Fatal(e)
	}
	defer httpListener.Close()
	httpServer := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { fmt.Fprint(w, "synthetic-local-payload") })}
	defer httpServer.Close()
	go httpServer.Serve(httpListener)
	udpListener, e := tn.ListenUDPAddrPort(netip.MustParseAddrPort("10.55.0.1:5353"))
	if e != nil {
		t.Fatal(e)
	}
	defer udpListener.Close()
	go func() {
		b := make([]byte, 1024)
		for {
			n, a, e := udpListener.ReadFrom(b)
			if e != nil {
				return
			}
			udpListener.WriteTo(b[:n], a)
		}
	}()
	cfg := fmt.Sprintf("[Interface]\nPrivateKey=%s\nAddress=10.55.0.2/24\nDNS=10.55.0.1\nMTU=1400\nS1=16\nS2=16\nS3=16\nS4=16\nHeaderProtectionKey=%s\nContentPaddingAddition=0-8\n[Peer]\nPublicKey=%s\nEndpoint=127.0.0.1:%d\nAllowedIPs=10.55.0.1/32\n", base64.StdEncoding.EncodeToString(cl.Bytes()), base64.StdEncoding.EncodeToString(hdr), base64.StdEncoding.EncodeToString(sv.PublicKey().Bytes()), serverPort)
	path := filepath.Join(t.TempDir(), "fake.conf")
	if e = os.WriteFile(path, []byte(cfg), 0600); e != nil {
		t.Fatal(e)
	}
	ha, sa := fmt.Sprintf("127.0.0.1:%d", httpPort), fmt.Sprintf("127.0.0.1:%d", socksPort)
	cmd := exec.Command(binary, "-c", path, "-http", ha, "-socks", sa)
	cmd.Stdout = os.Stdout
	cmd.Stderr = os.Stderr
	if e = cmd.Start(); e != nil {
		t.Fatal(e)
	}
	defer func() { cmd.Process.Kill(); cmd.Wait() }()
	ready := false
	for i := 0; i < 100; i++ {
		c, e := net.DialTimeout("tcp", ha, 50*time.Millisecond)
		if e == nil {
			c.Close()
			ready = true
			break
		}
		time.Sleep(50 * time.Millisecond)
	}
	if !ready {
		t.Fatal("proxy did not start")
	}
	u, _ := url.Parse("http://" + ha)
	tr := &http.Transport{Proxy: http.ProxyURL(u)}
	defer tr.CloseIdleConnections()
	client := &http.Client{Transport: tr, Timeout: 15 * time.Second}
	resp, e := client.Get("http://10.55.0.1:8080/")
	if e != nil {
		t.Fatal(e)
	}
	body, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if string(body) != "synthetic-local-payload" {
		t.Fatalf("HTTP proxy: %d %q", resp.StatusCode, body)
	}
	t.Log("AWG 3.1 HTTP traffic verified")
	// CONNECT request, then plain HTTP over the established tunnel.
	c, e := net.DialTimeout("tcp", ha, time.Second)
	if e != nil {
		t.Fatal(e)
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(10 * time.Second))
	fmt.Fprintf(c, "CONNECT 10.55.0.1:8080 HTTP/1.1\r\nHost: 10.55.0.1:8080\r\n\r\n")
	buf := make([]byte, 256)
	n, e := c.Read(buf)
	if e != nil || !strings.Contains(string(buf[:n]), "200 Connection Established") {
		t.Fatalf("CONNECT: %q, %v", buf[:n], e)
	}
	fmt.Fprintf(c, "GET / HTTP/1.1\r\nHost: 10.55.0.1\r\nConnection: close\r\n\r\n")
	data, e := io.ReadAll(c)
	if e != nil || !strings.Contains(string(data), "synthetic-local-payload") {
		t.Fatalf("CONNECT data: %q %v", data, e)
	}
	t.Log("HTTP CONNECT traffic verified")
	d, e := proxy.SOCKS5("tcp", sa, nil, &net.Dialer{Timeout: time.Second})
	if e != nil {
		t.Fatal(e)
	}
	dc := d.(proxy.ContextDialer)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	tcp, e := dc.DialContext(ctx, "tcp", "10.55.0.1:8080")
	if e != nil {
		t.Fatal(e)
	}
	defer tcp.Close()
	tcp.SetDeadline(time.Now().Add(10 * time.Second))
	fmt.Fprintf(tcp, "GET / HTTP/1.1\r\nHost: 10.55.0.1\r\nConnection: close\r\n\r\n")
	data, e = io.ReadAll(tcp)
	if e != nil || !strings.Contains(string(data), "synthetic-local-payload") {
		t.Fatalf("SOCKS TCP: %q %v", data, e)
	}
	t.Log("SOCKS5 TCP traffic verified")
	control, e := net.DialTimeout("tcp", sa, time.Second)
	if e != nil {
		t.Fatal(e)
	}
	defer control.Close()
	control.SetDeadline(time.Now().Add(10 * time.Second))
	control.Write([]byte{5, 1, 0})
	reply := make([]byte, 2)
	if _, e = io.ReadFull(control, reply); e != nil || reply[1] != 0 {
		t.Fatal("SOCKS greeting")
	}
	control.Write([]byte{5, 3, 0, 1, 0, 0, 0, 0, 0, 0})
	reply = make([]byte, 10)
	if _, e = io.ReadFull(control, reply); e != nil || reply[1] != 0 || reply[3] != 1 {
		t.Fatalf("associate: %v %v", reply, e)
	}
	relay := &net.UDPAddr{IP: net.IP(reply[4:8]), Port: int(reply[8])<<8 | int(reply[9])}
	udp, e := net.DialUDP("udp", nil, relay)
	if e != nil {
		t.Fatal(e)
	}
	defer udp.Close()
	udp.SetDeadline(time.Now().Add(10 * time.Second))
	packet := append([]byte{0, 0, 0, 1, 10, 55, 0, 1, 0x14, 0xe9}, []byte("synthetic-udp")...)
	udp.Write(packet)
	n, e = udp.Read(buf)
	if e != nil || !bytes.Equal(buf[:n], packet) {
		t.Fatalf("UDP relay: %q %v", buf[:n], e)
	}
	t.Log("SOCKS5 UDP traffic verified")
}
