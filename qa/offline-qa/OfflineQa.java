import java.nio.file.*;
import java.util.*;
import kotlin.Unit;
import ziops.*;
public class OfflineQa {
  static void check(boolean b,String m){if(!b)throw new AssertionError(m);}
  static void fail(Runnable r,String m){try{r.run();}catch(Exception e){return;}throw new AssertionError(m);}
  public static void main(String[] args) throws Exception {
    var p=Path.of(args[0]);var s=new Settings(p);
    var query=OperationsKt.queryDetails(s);
    check(query.containsValue("ZI Fixture") && query.containsValue("4 / 150") && query.containsValue("qa-1"), query.toString());
    System.out.println("PASS: UDP Query challenge and fields");
    var notifications=new ArrayList<String>();var replies=new ArrayList<String>();
    try(var r=new Rcon(x->{replies.add(x);return Unit.INSTANCE;},x->{notifications.add(x);return Unit.INSTANCE;},x->Unit.INSTANCE)){
      r.connect(s);check(r.getConnected(),"RCON didn't connect");
      check(r.send("status").equals("QA status"),"RCON response mismatch");
      check(notifications.contains("QA broadcast") && !replies.contains("QA broadcast"),"RCON routing");
      r.close(); check(!r.getConnected(),"RCON still connected");
    }
    System.out.println("PASS: WebRCON connect, command, broadcast, disconnect");
    var log=new ArrayList<String>();var progress=new ArrayList<Integer>();
    var rows=s.array("plugin_sources");
    OperationsKt.processPlugins(s,rows,false,x->{log.add(x);return Unit.INSTANCE;},(a,b)->{progress.add(a);return Unit.INSTANCE;});
    check(progress.equals(List.of(1,2,3)) && log.get(0).contains("2.0.0"),"plugin check "+log);
    progress.clear();log.clear();
    OperationsKt.processPlugins(s,rows,true,x->{log.add(x);return Unit.INSTANCE;},(a,b)->{progress.add(a);return Unit.INSTANCE;});
    check(progress.equals(List.of(1,2,3)), "plugin update progress");
    check(Files.readString(Path.of("Custom","2.0.0","CustomTest.cs")).contains("\"2.0.0\""),"custom copy missing");
    try(var ftp=new ServerFiles(s)){
      String folder=ftp.getBase().startsWith("/") ? ftp.getBase() : "/"+ftp.getBase();
      String plugins=folder+"/oxide/plugins/";
      check(new String(ftp.read(plugins+"A.cs")).contains("\"2.0.0\""),"normal update");
      check(new String(ftp.read(plugins+"CustomTest.cs")).contains("\"1.0.0\""),"custom overwritten");
      check(new String(ftp.read(plugins+"Bad.cs")).contains("\"1.0.0\""),"wrong plugin overwritten");
      check(ftp.getFtp().listFiles(plugins).length>=4,"FTP listing");
      String refusal=plugins+"Denied.cs";
      fail(()->ftp.write(refusal,new byte[]{9}),"rename refusal accepted");
      check(new String(ftp.read(refusal)).equals("old"),"rename refusal damaged original");
    }
    System.out.println("PASS: FTP listing, version check, normal/custom/rejected plugin updates, refused replacement");
    var plan=OperationsKt.wipePlan(s);check(plan.getFirst().contains("old.map"),"preview missing path"); plan.getSecond().invoke();
    try(var ftp=new ServerFiles(s)){
      String base="/"+ftp.getBase();
      check(!ftp.fileExists(base+"/old.map"),"wipe left file");
      check(!ftp.fileExists(base+"/clear/b.txt"),"wipe left child");
      check(ftp.fileExists(base+"/keep.txt"),"wipe damaged unrelated file");
      var cfg=new String(ftp.read(base+"/server.cfg"));
      check(cfg.contains("server.seed 25") && cfg.contains("server.worldsize 4250") && cfg.contains("server.hostname"),"bad cfg: "+cfg);
    }
    s.set("wipe_folders","././");fail(()->OperationsKt.wipePlan(s),"base alias accepted");
    System.out.println("PASS: wipe preview, named files and nested folders, seed/template, root rejection");
  }
}
