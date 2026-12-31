import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** One module-owned command loop. No TCP listener and no persistent request queue. */
final class BoxDaemon {
    private static final String SOCKET="box_for_root.manager.v1";
    private static final File STOPPING=BoxManager.file("run/daemon/stopping");
    private static final File MONITOR=BoxManager.file("run/daemon/status.json");
    static final String WORKER_COMPLETION_ENV="BOX_WORKER_COMPLETION_PIPE";
    static final int WORKER_COMPLETE=0;
    private static final long WORKER_EXIT_GRACE_NANOS=TimeUnit.MILLISECONDS.toNanos(500);
    private static final Set<String> LOCAL=new HashSet<>(Arrays.asList(
        "init","resume","guard-start","prepare","started","start-failed","geo-reload"));
    private static final List<Worker> workers=new ArrayList<>();
    private static boolean serving;
    private static String health="unknown",failure="";
    private static long checkedAt,nextCheck,nextSchedule,nextDnsCheck;
    private static Process dnsCheck;

    static boolean enabled(){
        return BoxManager.moduleEnabled()&&!STOPPING.exists();
    }

    static JSONObject ok(JSONObject data) throws Exception {
        return new JSONObject().put("ok",true).put("data",data);
    }

    // Commands used by the daemon's own scripts must never wait on their caller.
    static JSONObject route(String op,JSONObject input) throws Exception {
        if(LOCAL.contains(op))return ok(BoxManager.dispatch(op,input));
        if(op.equals("quiesce")||op.equals("daemon-stop"))return ok(stop(op.equals("quiesce")));
        boolean wake=requiresDaemon(op,input)||op.equals("schedule.save")&&input.optBoolean("enabled");
        LocalSocket socket=enabled()?connect():null;
        if(socket==null&&wake&&BoxManager.moduleEnabled()&&!op.equals("network-change")&&!op.equals("subscription.apply")
                &&(!STOPPING.exists()||op.equals("daemon-start")))
            socket=start();
        if(socket!=null)return exchange(socket,op,input);
        return ok(execute(op,input));
    }

    static boolean requiresDaemon(String op,JSONObject input){
        switch(op){
            case "service":return Arrays.asList("start","restart","reload").contains(input.optString("action"));
            case "config.delete":case "config.discard":return true;
            case "daemon-start":case "update":case "maintenance":case "reload":
            case "subscription.add":case "subscription.preview":case "subscription.confirm":case "source.select":
            case "network-change":case "subscription.apply":case "ctwap.apply":case "connection.test":return true;
            default:return false;
        }
    }

    // This gate also covers requests assembled by request.finish. No wrapped
    // operation can become a shell callback or bypass the daemon while offline.
    static JSONObject execute(String op,JSONObject input) throws Exception {
        if(LOCAL.contains(op))throw new BoxManager.Failure("INPUT","该操作仅限模块内部使用");
        if(op.equals("service")&&input.optString("action").equals("stop")){
            nextCheck=0;
            return BoxManager.service("stop");
        }
        if(BoxManager.file("run/manager-suspended.json").exists())
            throw new BoxManager.Failure("BUSY","模块升级期间无法访问配置，请稍后再试");
        if(requiresDaemon(op,input)){
            if(!enabled())throw new BoxManager.Failure("DISABLED","模块正在停用或升级");
            if(!serving)throw new BoxManager.Failure("DAEMON_OFFLINE","Box 后台未运行，请在概览中启动后台");
        }
        switch(op){
            case "daemon-start":return state(new JSONObject());
            case "network-change":
                if(!BoxManager.running())return new JSONObject().put("applied",false);
                BoxManager.require(BoxManager.script("net.inotify","apply"),"网络事件处理失败");
                return new JSONObject().put("applied",true);
            case "subscription.apply":
                nextCheck=0;
                String path=input.getString("path");
                boolean applied=BoxManager.running()&&BoxManager.applyPending(true,path,true);
                return new JSONObject().put("applied",applied);
            case "service":case "reload":
                nextCheck=0;
                break;
            case "schedule.save":case "backup.restore":
                nextSchedule=0;
                break;
        }
        JSONObject data=BoxManager.dispatch(op,input);
        if(op.equals("status")||op.equals("diagnostics")){
            if(!serving)data.put("scheduler_running",false);
            return state(data);
        }
        return data;
    }

    static void launchWorker(ProcessBuilder builder) throws Exception {
        if(!serving||!enabled())throw new BoxManager.Failure("DISABLED","后台已停止接收任务");
        builder.environment().put(WORKER_COMPLETION_ENV,"1");
        workers.add(new Worker(builder.start()));
    }

    static final class Worker {
        final Process process;
        InputStream completion;
        boolean finished;
        long finishedAt;

        Worker(Process process){
            this.process=process;
            completion=process.getInputStream();
        }
    }

    static void reapWorkers(List<Worker> workers,long now){
        for(Iterator<Worker> it=workers.iterator();it.hasNext();){
            Worker worker=it.next();
            if(!worker.process.isAlive()){
                it.remove();
                continue;
            }
            if(worker.completion!=null){
                try{
                    if(worker.completion.available()>0){
                        worker.finished=worker.completion.read()==WORKER_COMPLETE;
                        worker.finishedAt=now;
                        worker.completion=null;
                    }
                }catch(IOException error){
                    worker.completion=null;
                    System.err.println("Cannot read worker completion: "+error.getMessage());
                }
            }
            // The private byte arrives only after the worker released its
            // lock and finished all writes, even if its JVM will not exit.
            if(worker.finished&&now-worker.finishedAt>=WORKER_EXIT_GRACE_NANOS){
                worker.process.destroyForcibly();
                worker.finished=false;
            }
        }
    }

    static boolean applySubscription(File candidate) throws Exception {
        JSONObject response=route("subscription.apply",new JSONObject().put("path",candidate.getCanonicalPath()));
        if(!response.getBoolean("ok")){
            JSONObject error=response.getJSONObject("error");
            throw new BoxManager.Failure(error.getString("code"),error.getString("message"));
        }
        return response.getJSONObject("data").getBoolean("applied");
    }

    static JSONObject state(JSONObject out) throws Exception {
        return out.put("daemon_running",serving).put("daemon_pid",serving?android.os.Process.myPid():0)
            .put("daemon_health",health).put("daemon_checked_at",checkedAt).put("daemon_error",failure);
    }

    private static LocalSocket start() throws Exception {
        try(BoxManager.Guard gate=new BoxManager.Guard("daemon-control",true)){
            if(!BoxManager.moduleEnabled())throw new BoxManager.Failure("DISABLED","模块已停用或正在升级");
            // No shutdown can still be holding the control lock.
            if(STOPPING.exists()&&!STOPPING.delete())throw new IOException("无法清除上次停止标记");
            LocalSocket socket=connect();
            if(socket!=null)return socket;
            BoxManager.require(BoxManager.script("box.api","daemon-launch"),"启动 Box 后台失败");
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
            do{
                Thread.sleep(100);
                socket=connect();
                if(socket!=null)return socket;
            }while(System.nanoTime()<deadline&&enabled());
            throw new BoxManager.Failure("DAEMON_OFFLINE","Box 后台未能就绪，请在概览恢复后台后重试。");
        }
    }

    // Signal out-of-band: an upgrade can stop admissions while a service
    // command is in progress. The server releases its lock after its workers.
    private static JSONObject stop(boolean upgrade) throws Exception {
        try(BoxManager.Guard gate=new BoxManager.Guard("daemon-control",false)){
            File suspended=BoxManager.file("run/manager-suspended.json");
            if(upgrade&&suspended.exists())
                throw new BoxManager.Failure("BUSY","已有升级正在暂停后台");
            boolean paused=false,drained=false;
            try{
                if(upgrade){
                    BoxManager.save(suspended,new JSONObject().put("reason","module-upgrade")
                        .put("created",System.currentTimeMillis()).put("protocol",2));
                    paused=true;
                }
                BoxManager.save(STOPPING,new JSONObject());
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(45);
                while(true){
                    try(BoxManager.Guard d=new BoxManager.Guard("daemon",false);
                        BoxManager.Guard w=new BoxManager.Guard("worker",false);
                        BoxManager.Guard s=new BoxManager.Guard("scheduler",false)){
                        drained=true;
                        break;
                    }catch(BoxManager.Failure busy){
                        if(System.nanoTime()>=deadline)throw new BoxManager.Failure("BUSY","后台任务尚未退出，请稍后重试");
                        Thread.sleep(150);
                    }
                }
                return new JSONObject().put("daemon_running",false).put("suspended",upgrade);
            }finally{
                STOPPING.delete();
                if(paused&&!drained)suspended.delete();
            }
        }
    }

    // Retrying is allowed only before any request bytes have been written.
    private static LocalSocket connect() throws Exception {
        LocalSocket socket=new LocalSocket();
        try{
            socket.connect(new LocalSocketAddress(SOCKET));
        }catch(IOException absent){
            socket.close();
            return null;
        }
        try{
            verifyPeer(socket.getPeerCredentials().getUid());
            socket.setSoTimeout(270000);
            return socket;
        }catch(Exception invalid){
            socket.close();
            throw invalid;
        }
    }

    static void verifyPeer(int uid) throws BoxManager.Failure {
        if(uid!=0)throw new BoxManager.Failure("DAEMON_PEER","Box 后台连接身份不符");
    }

    static JSONObject exchange(LocalSocket channel,String op,JSONObject input) throws Exception {
        try(LocalSocket socket=channel){
            write(socket.getOutputStream(),new JSONObject().put("op",op).put("input",input),128*1024);
            return read(socket.getInputStream(),BoxManager.CONFIG_LIMIT);
        }catch(IOException lost){
            throw new BoxManager.Failure("DAEMON_IO","后台连接中断，操作可能已执行，请刷新查看结果");
        }
    }

    static void write(OutputStream stream,JSONObject json,int limit) throws Exception {
        byte[] data=json.toString().getBytes(StandardCharsets.UTF_8);
        if(data.length>limit)throw new BoxManager.Failure("LIMIT","后台消息过大");
        DataOutputStream out=new DataOutputStream(stream);
        out.writeInt(data.length);
        out.write(data);
        out.flush();
    }

    static JSONObject read(InputStream stream,int limit) throws Exception {
        DataInputStream in=new DataInputStream(stream);
        int length=in.readInt();
        if(length<2||length>limit)throw new BoxManager.Failure("LIMIT","后台消息长度无效");
        byte[] data=new byte[length];
        in.readFully(data);
        return new JSONObject(new String(data,StandardCharsets.UTF_8));
    }

    interface Handler {JSONObject handle(String op,JSONObject input) throws Exception;}

    static void serveOne(InputStream in,OutputStream out,Handler handler) throws Exception {
        JSONObject reply;
        try{
            JSONObject request=read(in,128*1024);
            reply=ok(handler.handle(request.getString("op"),request.getJSONObject("input")));
        }catch(Exception bad){reply=BoxManager.failure(bad);}
        try{write(out,reply,BoxManager.CONFIG_LIMIT);}
        catch(BoxManager.Failure limit){write(out,BoxManager.failure(limit),BoxManager.CONFIG_LIMIT);}
    }

    static String formatLogTime(long millis){
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss",Locale.ROOT).format(new Date(millis));
    }

    static void recordHealth(boolean running,BoxManager.Result check){
        if(!serving)return;
        String previous=health;
        health=!running?"stopped":check.code==0?"healthy":BoxManager.checkBusy(check)?"busy":"unhealthy";
        failure=health.equals("unhealthy")?BoxManager.safe(check.text):"";
        checkedAt=System.currentTimeMillis();
        nextCheck=android.os.SystemClock.elapsedRealtime()+30000;
        if(!health.equals(previous)){
            System.err.println(formatLogTime(checkedAt)+" "+health+" "+failure);
            saveHealth();
        }
    }

    private static void saveHealth(){
        try{BoxManager.save(MONITOR,state(new JSONObject()));}
        catch(Exception error){System.err.println("Cannot write monitor state");}
    }

    static boolean forwardingDisabled(BoxManager.Result check){
        return check!=null&&check.code!=0&&check.text!=null&&(
            check.text.contains("IPv4 forwarding is disabled.")||
            check.text.contains("IPv6 forwarding is disabled."));
    }

    private static void monitor(){
        if(BoxManager.PREPARING.exists())return;
        String previous=health;
        try{
            boolean running=BoxManager.running();
            BoxManager.Result check=running?BoxManager.exec(10,BoxManager.SHELL,BoxManager.file("scripts/box.iptables").getPath(),"check"):null;
            if(running&&forwardingDisabled(check)){
                BoxManager.Result repair=BoxManager.exec(10,BoxManager.SHELL,BoxManager.file("scripts/box.iptables").getPath(),"repair-forwarding");
                if(repair.code==0){
                    if(!repair.text.isEmpty())
                        System.err.println(formatLogTime(System.currentTimeMillis())+" repaired "+BoxManager.safe(repair.text));
                    check=BoxManager.exec(10,BoxManager.SHELL,BoxManager.file("scripts/box.iptables").getPath(),"check");
                }
            }
            recordHealth(running,check);
            if(previous.equals(health))saveHealth();
        }catch(Exception e){
            health="unknown";
            failure="无法检查代理状态";
            checkedAt=System.currentTimeMillis();
            saveHealth();
        }
    }

    // UI status reads can defer monitor(). Keep DNS recovery on its own clock
    // and track the helper with the other workers during shutdown.
    private static void checkDns() throws Exception {
        if(!health.equals("healthy")||BoxManager.PREPARING.exists()||
           (dnsCheck!=null&&dnsCheck.isAlive()))return;
        String[] live=BoxManager.read(BoxManager.file("run/network.state")).split(" ",5);
        if(live.length<5||!live[2].equals("clash")||!live[3].equals("tun"))return;
        ProcessBuilder helper=new ProcessBuilder(BoxManager.SHELL,BoxManager.file("scripts/ctwap-dns.sh").getPath(),"--watch");
        helper.environment().put("PATH",BoxManager.commandPath());
        helper.redirectError(ProcessBuilder.Redirect.appendTo(BoxManager.file("run/ctwap-dns.log")));
        dnsCheck=helper.start();
        workers.add(new Worker(dnsCheck));
    }

    static void serve() throws Exception {
        verifyPeer(android.os.Process.myUid());
        try(BoxManager.Guard singleton=new BoxManager.Guard("daemon",false)){
            if(!enabled())return;
            BoxManager.initialize();
            try{BoxActivation.removeLegacyHistory();}
            catch(Exception error){BoxManager.logFailure("清理旧配置历史",error.getMessage());}
            BoxManager.cleanup();
            try(LocalServerSocket listener=new LocalServerSocket(SOCKET)){
                serving=true;
                StructPollfd poll=new StructPollfd();
                poll.fd=listener.getFileDescriptor();
                poll.events=(short)OsConstants.POLLIN;
                while(true){
                    reapWorkers(workers,System.nanoTime());
                    boolean accepting=enabled();
                    if(!accepting&&workers.isEmpty())break;
                    if(accepting){
                        long now=android.os.SystemClock.elapsedRealtime();
                        if(now>=nextCheck){
                            nextCheck=now+30000;
                            monitor();
                        }
                        if(now>=nextDnsCheck){
                            nextDnsCheck=now+30000;
                            if(enabled())try{checkDns();}
                            catch(Exception e){System.err.println("DNS check failed: "+e.getClass().getSimpleName());}
                        }
                        if(now>=nextSchedule){
                            nextSchedule=now+30000;
                            if(enabled())try{BoxManager.scheduleTick();}
                            catch(Exception e){System.err.println("Schedule check failed: "+e.getClass().getSimpleName());}
                        }
                    }
                    // Keep the listener and lock until workers are gone, so
                    // a timed-out quiesce can resume this same daemon.
                    try{
                        if(Os.poll(new StructPollfd[]{poll},accepting?1000:150)==0)continue;
                    }catch(ErrnoException e){
                        if(e.errno==OsConstants.EINTR)continue;
                        throw e;
                    }
                    try(LocalSocket socket=listener.accept()){
                        verifyPeer(socket.getPeerCredentials().getUid());
                        socket.setSoTimeout(5000);
                        serveOne(socket.getInputStream(),socket.getOutputStream(),(op,input)->{
                            if(!enabled())throw new BoxManager.Failure("BUSY","后台正在停止，操作未执行");
                            return execute(op,input);
                        });
                    }catch(Exception client){
                        // No replay: a disconnected caller may have committed a command.
                        System.err.println("Box IPC ended: "+client.getClass().getSimpleName());
                    }
                }
            }finally{
                serving=false;
                MONITOR.delete();
                BoxManager.file("run/scheduler/status.json").delete();
            }
        }
    }
}
