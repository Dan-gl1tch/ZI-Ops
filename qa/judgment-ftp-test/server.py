"""Loopback-only FTP fixture with a virtual hosting directory containing a colon."""
import socketserver,socket,posixpath,threading,json
from pathlib import Path
FILES={};GUARD=threading.Lock();BASE='/Rust:test_35200-Server/root'
class Session(socketserver.StreamRequestHandler):
 def handle(self):
  self.cwd='/';self.passive=None;self.reply('220 Test FTP')
  try:
   for line in self.rfile:
    parts=line.decode('utf-8').rstrip('\r\n').split(' ',1);cmd=parts[0].upper();arg=parts[1] if len(parts)>1 else ''
    p=posixpath.normpath(posixpath.join(self.cwd,arg))
    if cmd=='USER':self.reply('331 Password')
    elif cmd=='PASS':self.reply('230 Logged in')
    elif cmd in ('TYPE','OPTS','NOOP'):self.reply('200 OK')
    elif cmd=='SYST':self.reply('215 UNIX Type: L8')
    elif cmd=='PWD':self.reply('257 "'+self.cwd+'"')
    elif cmd=='CWD':
     if p in ('/',BASE,BASE+'/oxide',BASE+'/oxide/plugins'):self.cwd=p;self.reply('250 Directory changed')
     else:self.reply('550 Directory unavailable')
    elif cmd in ('PASV','EPSV'):
     if self.passive:self.passive.close()
     self.passive=socket.socket();self.passive.bind(('127.0.0.1',0));self.passive.listen(1);port=self.passive.getsockname()[1]
     self.reply(f'227 Entering Passive Mode (127,0,0,1,{port//256},{port%256})' if cmd=='PASV' else f'229 Entering Extended Passive Mode (|||{port}|)')
    elif cmd in ('LIST','RETR','STOR'):
     if cmd=='LIST' and p not in ('/',BASE,BASE+'/oxide',BASE+'/oxide/plugins'):
      self.reply('550 LIST file is not supported');continue
     with GUARD:content=FILES.get(p)
     if cmd=='RETR' and content is None:self.reply('550 Missing');continue
     self.reply('150 Data connection')
     data,_=self.passive.accept();self.passive.close();self.passive=None
     try:
      if cmd=='STOR':
       chunks=[]
       while True:
        piece=data.recv(65536)
        if not piece:break
        chunks.append(piece)
       with GUARD:FILES[p]=b''.join(chunks)
      elif cmd=='RETR':data.sendall(content)
      else:
       with GUARD:entries=[(n,v) for n,v in FILES.items() if posixpath.dirname(n)==p]
       for name,value in entries:data.sendall(f'-rw-r--r-- 1 owner group {len(value)} Dec 03 12:00 {posixpath.basename(name)}\r\n'.encode())
     finally:data.close()
     self.reply('226 Transfer complete')
    elif cmd=='DELE':
     with GUARD:found=FILES.pop(p,None)
     self.reply('250 Deleted' if found is not None else '550 Missing')
    elif cmd=='QUIT':self.reply('221 Bye');break
    else:self.reply('502 Unsupported')
  finally:
   if self.passive:self.passive.close()
 def reply(self,text):self.wfile.write((text+'\r\n').encode());self.wfile.flush()
class Server(socketserver.ThreadingTCPServer):
 allow_reuse_address=True
 daemon_threads=True
if __name__=='__main__':
 with Server(('127.0.0.1',0),Session) as s:
  Path(__file__).with_name('port.txt').write_text(str(s.server_address[1]))
  s.serve_forever()
