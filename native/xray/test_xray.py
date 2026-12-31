"""Loopback-only checks for the same client configuration shape as VlessParser.generateXrayConfig."""
import contextlib, http.client, http.server, json, os, pathlib, socket, struct, subprocess, tempfile, threading, time, uuid, base64, sys
XRAY=pathlib.Path(sys.argv[1]).resolve()
UID=str(uuid.uuid4())
def port():
    with socket.socket() as s:
        s.bind(("127.0.0.1",0));return s.getsockname()[1]
def listen(sock,p): return sock.connect(("127.0.0.1",p))
def client_config(server, socks, http, stream=None, flow=None):
    settings={"address":"127.0.0.1","port":server,"id":UID,"encryption":"none"}
    if flow: settings["flow"]=flow
    return {"log":{"loglevel":"warning"},"inbounds":[{"tag":"socks-in","listen":"127.0.0.1","port":socks,"protocol":"socks","settings":{"auth":"noauth","udp":True},"sniffing":{"enabled":True,"destOverride":["http","tls","quic"]}},{"tag":"http-in","listen":"127.0.0.1","port":http,"protocol":"http"}],"outbounds":[{"tag":"proxy","protocol":"vless","settings":settings,"streamSettings":stream or {"network":"tcp","security":"none"}},{"tag":"direct","protocol":"freedom"}]}
class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        data=b"synthetic-local-xray"
        self.send_response(200);self.send_header("Content-Length",str(len(data)));self.end_headers();self.wfile.write(data)
    def log_message(self,*args):pass
def recvall(s,n):
    b=b""
    while len(b)<n:
        p=s.recv(n-len(b))
        if not p:raise RuntimeError("unexpected EOF")
        b+=p
    return b
def addr(s):
    h=recvall(s,4)
    if h[:2]!=b'\x05\x00':raise RuntimeError(f"SOCKS response {h!r}")
    if h[3]==1: a=socket.inet_ntoa(recvall(s,4))
    elif h[3]==4:a=socket.inet_ntop(socket.AF_INET6,recvall(s,16))
    elif h[3]==3:a=recvall(s,recvall(s,1)[0]).decode()
    else: raise RuntimeError("wrong address type")
    return a,struct.unpack("!H",recvall(s,2))[0]
def ready(proc,p):
    for _ in range(100):
        if proc.poll() is not None: raise RuntimeError(f"Xray exited {proc.returncode}")
        try:
            with socket.create_connection(("127.0.0.1",p),.1):return
        except OSError:time.sleep(.05)
    raise RuntimeError("Xray not ready")
def stop(p):
    p.terminate()
    try:p.wait(2)
    except subprocess.TimeoutExpired:p.kill();p.wait()
with tempfile.TemporaryDirectory() as td:
    path=pathlib.Path(td)
    test_server_port, socks_port, http_port=port(),port(),port()
    # Pure config validation, no connections are attempted.
    password=base64.urlsafe_b64encode(bytes(range(1,33))).rstrip(b"=").decode()
    fixtures=[
      ("TCP",{"network":"tcp","security":"none"},None),
      ("TLS",{"network":"tcp","security":"tls","tlsSettings":{"serverName":"example.invalid","fingerprint":"chrome","alpn":["h2","http/1.1"]}},None),
      ("REALITY",{"network":"tcp","security":"reality","realitySettings":{"show":False,"fingerprint":"chrome","serverName":"example.invalid","password":password,"shortId":"12ab","spiderX":"/"}}, "xtls-rprx-vision"),
      ("WS",{"network":"ws","security":"none","wsSettings":{"path":"/fixture","headers":{"Host":"example.invalid"}}},None),
      ("gRPC",{"network":"grpc","security":"none","grpcSettings":{"serviceName":"fixture"}},None),
      ("HTTPUpgrade",{"network":"httpupgrade","security":"none","httpupgradeSettings":{"path":"/fixture","host":"example.invalid"}},None),
      ("XHTTP",{"network":"xhttp","security":"none","xhttpSettings":{"path":"/fixture","host":"example.invalid"}},None),
      ("SplitHTTP",{"network":"splithttp","security":"none","xhttpSettings":{"path":"/fixture","host":"example.invalid"}},None),
    ]
    for name,stream,flow in fixtures:
        p=path/"check.json";p.write_text(json.dumps(client_config(test_server_port,socks_port,http_port,stream,flow)))
        r=subprocess.run([XRAY,"run","-test","-c",p],cwd=path,capture_output=True,text=True,timeout=10)
        if r.returncode:raise RuntimeError(f"{name}: {r.stdout} {r.stderr}")
        print(f"PASS config: {name}",flush=True)
    target=http.server.ThreadingHTTPServer(("127.0.0.1",0),Handler)
    threading.Thread(target=target.serve_forever,daemon=True).start()
    target_port=target.server_address[1]
    udp=socket.socket(socket.AF_INET,socket.SOCK_DGRAM);udp.bind(("127.0.0.1",0));udp_port=udp.getsockname()[1]
    def echo():
        try:
            while True:
                data,a=udp.recvfrom(1024);udp.sendto(data,a)
        except OSError: return
    threading.Thread(target=echo,daemon=True).start()
    server={"log":{"loglevel":"warning"},"inbounds":[{"listen":"127.0.0.1","port":test_server_port,"protocol":"vless","settings":{"clients":[{"id":UID}],"decryption":"none"},"streamSettings":{"network":"tcp","security":"none"}}],"outbounds":[{"protocol":"freedom","settings":{"finalRules":[{"action":"allow","ip":["127.0.0.1/32"],"network":"tcp","port":str(target_port)},{"action":"allow","ip":["127.0.0.1/32"],"network":"udp","port":str(udp_port)},{"action":"block"}]}}]}
    sp=path/"server.json";sp.write_text(json.dumps(server))
    cp=path/"client.json";cp.write_text(json.dumps(client_config(test_server_port,socks_port,http_port)))
    with contextlib.ExitStack() as stack:
        srv=subprocess.Popen([XRAY,"run","-c",sp],cwd=path,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL);stack.callback(stop,srv);ready(srv,test_server_port)
        cli=subprocess.Popen([XRAY,"run","-c",cp],cwd=path,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL);stack.callback(stop,cli);ready(cli,http_port);ready(cli,socks_port)
        conn=http.client.HTTPConnection("127.0.0.1",http_port,timeout=10);conn.request("GET",f"http://127.0.0.1:{target_port}/")
        resp=conn.getresponse();assert resp.status==200 and resp.read()==b"synthetic-local-xray";conn.close();print("PASS VLESS HTTP traffic",flush=True)
        with socket.create_connection(("127.0.0.1",http_port),10) as c:
            c.sendall(f"CONNECT 127.0.0.1:{target_port} HTTP/1.1\r\nHost: 127.0.0.1:{target_port}\r\n\r\n".encode())
            b=b""
            while not b.endswith(b"\r\n\r\n"):b+=recvall(c,1)
            assert b"200" in b
            c.sendall(f"GET / HTTP/1.1\r\nHost: 127.0.0.1:{target_port}\r\nConnection: close\r\n\r\n".encode())
            out=b""
            while True:
                p=c.recv(4096)
                if not p:break
                out+=p
            assert b"synthetic-local-xray" in out
        print("PASS VLESS HTTP CONNECT",flush=True)
        with socket.create_connection(("127.0.0.1",socks_port),10) as c:
            c.sendall(b"\x05\x01\x00");assert recvall(c,2)==b"\x05\x00"
            c.sendall(b"\x05\x01\x00\x01"+socket.inet_aton("127.0.0.1")+struct.pack("!H",target_port));addr(c)
            c.sendall(f"GET / HTTP/1.1\r\nHost: 127.0.0.1:{target_port}\r\nConnection: close\r\n\r\n".encode());out=b""
            while True:
                p=c.recv(4096)
                if not p:break
                out+=p
            assert b"synthetic-local-xray" in out
        print("PASS VLESS SOCKS5 TCP",flush=True)
        with socket.create_connection(("127.0.0.1",socks_port),10) as c, socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as d:
            c.sendall(b"\x05\x01\x00");assert recvall(c,2)==b"\x05\x00"
            d.bind(("127.0.0.1",0));d.settimeout(10)
            c.sendall(b"\x05\x03\x00\x01"+socket.inet_aton("127.0.0.1")+struct.pack("!H",d.getsockname()[1]));a,p=addr(c)
            assert a in ("127.0.0.1","0.0.0.0")
            payload=b"synthetic-local-udp"
            d.sendto(b"\x00\x00\x00\x01"+socket.inet_aton("127.0.0.1")+struct.pack("!H",udp_port)+payload,("127.0.0.1",p))
            data,_=d.recvfrom(1024);assert data.endswith(payload)
        print("PASS VLESS SOCKS5 UDP",flush=True)
    target.shutdown();target.server_close();udp.close()
print("12/12 passed")
