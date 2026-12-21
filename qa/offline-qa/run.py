from pathlib import Path
import base64, hashlib, http.server, json, os, socketserver, struct, subprocess, sys, tempfile, threading
APP=Path(sys.argv[1]).resolve(strict=True)
FIXTURE=Path(__file__).resolve().parents[1]/"judgment-ftp-test"/"server.py"
s=FIXTURE.read_text(encoding="utf-8-sig")
s=s.replace("class Session(", "DIRS={'/',BASE,BASE+'/oxide',BASE+'/oxide/plugins',BASE+'/clear',BASE+'/clear/child'}\nclass Session(")
s=s.replace("p in ('/',BASE,BASE+'/oxide',BASE+'/oxide/plugins')","p in DIRS").replace("p not in ('/',BASE,BASE+'/oxide',BASE+'/oxide/plugins')","p not in DIRS")
s=s.replace("       for name,value in entries:", "       for folder in sorted(DIRS):\n        if folder != p and posixpath.dirname(folder)==p:data.sendall(f'drwxr-xr-x 1 owner group 0 Dec 03 12:00 {posixpath.basename(folder)}\\r\\n'.encode())\n       for name,value in entries:")
anchor="    elif cmd=='DELE':"
assert s.count(anchor)==1
s=s.replace(anchor,'''    elif cmd=='RNFR':
     with GUARD: exists=p in FILES
     self.pending=p if exists else None
     self.reply('350 Destination required' if exists else '550 Missing')
    elif cmd=='RNTO':
     with GUARD:
      source=getattr(self,'pending',None)
      ok=source in FILES and not p.endswith('/Denied.cs')
      if ok: FILES[p]=FILES.pop(source)
     self.pending=None
     self.reply('250 Renamed' if ok else '550 Cannot rename')
    elif cmd=='RMD':
     with GUARD:
      ok=p in DIRS and not any(q.startswith(p+'/') for q in FILES.keys()|DIRS)
      if ok: DIRS.remove(p)
     self.reply('250 Removed' if ok else '550 Cannot remove')
'''+anchor)
ns={"__name__":"zi_local_test"}
exec(compile(s,str(FIXTURE),"exec"),ns)
BASE=ns["BASE"]
FILES=ns["FILES"]
def cs(name,version):
    return f'[Info("{name}", "QA", "{version}")]\n'.encode()
class Http(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        names={"/A.cs":"A","/CustomTest.cs":"CustomTest","/Bad.cs":"Other"}
        body=cs(names[self.path],"2.0.0")
        self.send_response(200); self.send_header("Content-Length",str(len(body)));self.end_headers();self.wfile.write(body)
    def log_message(self,*a): pass
class Query(socketserver.BaseRequestHandler):
    def handle(self):
        req,sock=self.request
        token=b"qa!!"
        ans=(b"\xff"*4+b"\x49\x11ZI Fixture\0map\0rust\0Rust\0"+struct.pack("<H",1)+bytes([4,150,0,100,119,0,1])+b"qa-1\0") if req.endswith(token) else b"\xff"*4+b"\x41"+token
        sock.sendto(ans,self.client_address)
class Ws(socketserver.StreamRequestHandler):
    def handle(self):
        head=self.rfile.readline()
        if not head.startswith(b"GET /qa-secret "): return
        h={}
        while (line:=self.rfile.readline().strip()):
            k,v=line.split(b":",1); h[k.lower()]=v.strip()
        key=base64.b64encode(hashlib.sha1(h[b"sec-websocket-key"]+b"258EAFA5-E914-47DA-95CA-C5AB0DC85B11").digest())
        self.wfile.write(b"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "+key+b"\r\n\r\n")
        fst,n=self.rfile.read(2); n&=127
        if n==126: n=struct.unpack("!H",self.rfile.read(2))[0]
        mask=self.rfile.read(4); payload=self.rfile.read(n)
        request=json.loads(bytes(v^mask[i%4] for i,v in enumerate(payload)))
        assert request["Message"]=="status"
        for ident,msg in [(0,"QA broadcast"),(request["Identifier"],"QA status")]:
            raw=json.dumps({"Identifier":ident,"Message":msg}).encode()
            self.wfile.write(bytes([0x81,len(raw)])+raw)
        self.wfile.flush()
        self.rfile.read()
def run():
  with ns["Server"](("127.0.0.1",0),ns["Session"]) as ftp, socketserver.UDPServer(("127.0.0.1",0),Query) as udp, socketserver.ThreadingTCPServer(("127.0.0.1",0),Ws) as ws, http.server.ThreadingHTTPServer(("127.0.0.1",0),Http) as httpd, tempfile.TemporaryDirectory(prefix="zi-offline-qa-") as work:
    ws.daemon_threads=True
    all_servers=(ftp,udp,ws,httpd)
    for server in all_servers: threading.Thread(target=server.serve_forever,daemon=True).start()
    try:
        w=Path(work)
        cfg=w/"template.cfg";cfg.write_text('server.hostname "ZA"\nserver.seed 1\n',encoding="utf-8")
        config=w/"fixture.json"
        config.write_text(json.dumps({"ftp_host":"127.0.0.1","ftp_port":str(ftp.server_address[1]),"ftp_user":"test","ftp_pass":"test","ftp_base":BASE.lstrip("/"),"rcon_host":"127.0.0.1","rcon_port":str(ws.server_address[1]),"rcon_pass":"qa-secret","query_host":"127.0.0.1","query_port":str(udp.server_address[1]),"wipe_files":"old.map","wipe_folders":"clear","wipe_change_seed":True,"wipe_seed":"25","wipe_worldsize":"4250","wipe_cfg_template":str(cfg),"custom_plugins":["CustomTest"],"plugin_sources":[{"name":n,"url":f"http://127.0.0.1:{httpd.server_address[1]}/{n}.cs"} for n in ("A","CustomTest","Bad")]}),encoding="utf-8")
        plugin_base=BASE+"/oxide/plugins/"
        FILES.update({plugin_base+n+".cs":cs(n,"1.0.0") for n in ("A","CustomTest","Bad")})
        FILES.update({plugin_base+"Denied.cs":b"old",BASE+"/old.map":b"x",BASE+"/clear/b.txt":b"x",BASE+"/clear/child/a.txt":b"x",BASE+"/keep.txt":b"ok",BASE+"/server.cfg":b"old configuration"})
        java=["java","-cp",str(APP/"app"/"*")]
        subprocess.run(java+[str(Path(__file__).with_name("OfflineQa.java").resolve()),str(config)],cwd=work,check=True,timeout=70)
        subprocess.run(java+["ziops.MainKt","--ftp-self-test="+str(ftp.server_address[1])],cwd=work,check=True,timeout=30)
        assert not any(n.endswith(".part") or "/clear/" in n for n in FILES)
        assert FILES[BASE+"/keep.txt"]==b"ok"
        print("PASS: Judgment on/off and final fixture integrity",flush=True)
    finally:
        for server in all_servers: server.shutdown()
run()
