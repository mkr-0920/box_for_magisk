import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLException;
import org.json.JSONArray;
import org.json.JSONObject;

/** Readiness, live connectivity and the identity of the current configuration. */
final class BoxActivation {
    static final String[] DNS_HOSTS={
        "connectivitycheck.platform.hicloud.com",
        "connect.rom.miui.com",
        "www.baidu.com"
    };
    static final String[] DOMESTIC_URLS={
        "https://connectivitycheck.platform.hicloud.com/generate_204",
        "https://connect.rom.miui.com/generate_204",
        "https://www.baidu.com/"
    };
    static final String[] OVERSEAS_URLS={
        "https://cp.cloudflare.com/generate_204",
        "https://www.gstatic.com/generate_204",
        "https://www.apple.com/library/test/success.html"
    };
    private static final long DNS_TIMEOUT_MS=4000L;
    private static final long HTTP_RACE_TIMEOUT_MS=6500L;
    private static final int HTTP_CONNECT_TIMEOUT_MS=5000;
    private static final int HTTP_READ_TIMEOUT_MS=5000;
    private static final AtomicBoolean TEST_RUNNING=new AtomicBoolean();

    interface DnsResolver {
        void resolve(String host) throws Exception;
    }

    interface HttpProbe {
        int probe(String url,int connectTimeoutMs,int readTimeoutMs,List<HttpURLConnection> active,AtomicBoolean cancelled) throws Exception;
    }

    private static final class ProbeOutcome {
        final boolean ok;
        final String host;
        final int status;
        final long elapsedMs;
        final String reason;

        private ProbeOutcome(boolean ok,String host,int status,long elapsedMs,String reason) {
            this.ok=ok;
            this.host=host;
            this.status=status;
            this.elapsedMs=elapsedMs;
            this.reason=reason;
        }

        static ProbeOutcome ok(String host,int status,long elapsedMs) {
            return new ProbeOutcome(true,host,status,elapsedMs,"");
        }

        static ProbeOutcome fail(String host,String reason) {
            return new ProbeOutcome(false,host,0,0L,reason);
        }
    }

    static String readiness(boolean installed,File config) throws IOException {
        if(!installed)return "missing_core";
        if(!config.isFile())return "missing_config";
        try(BufferedReader reader=new BufferedReader(new InputStreamReader(Files.newInputStream(config.toPath()),StandardCharsets.UTF_8))){
            String line;
            while((line=reader.readLine())!=null){
                if(line.startsWith("\ufeff"))line=line.substring(1);
                line=line.split("#",2)[0].trim();
                if(!Arrays.asList("","---","...","{}","null","~").contains(line))return "ready";
            }
        }
        return "missing_config";
    }

    static String appliedMode(boolean running) throws IOException {
        if(!running)return null;
        return appliedMode(BoxManager.read(BoxManager.file("run/network.state")),
            BoxManager.read(new File("/proc/sys/kernel/random/boot_id")).trim(),
            BoxManager.read(BoxManager.file("run/box.pid")).trim());
    }

    static String appliedMode(String state,String boot,String pid) {
        String[] fields=state.split("\n",2)[0].trim().split("\\s+");
        if(fields.length!=13||!pid.matches("[1-9][0-9]*")||boot.isEmpty()||
            !boot.equals(fields[0])||!pid.equals(fields[1]))return null;
        return Arrays.asList("tun","tproxy","redirect","mixed","enhance").contains(fields[3])?fields[3]:null;
    }

    static File currentRecord(String core) {
        return BoxManager.file("run/config-active-"+core+".json");
    }

    private static String bootId() throws IOException {
        return BoxManager.read(new File("/proc/sys/kernel/random/boot_id")).trim();
    }

    private static String currentPid() throws IOException {
        return BoxManager.read(BoxManager.file("run/box.pid")).trim();
    }

    private static boolean sameProcess(JSONObject current,String boot,String pid) {
        return !boot.isEmpty()&&pid.matches("[1-9][0-9]*")
            &&boot.equals(current.optString("boot"))&&pid.equals(current.optString("pid"));
    }

    static JSONObject configurationIdentity(File source,String name,String boot,String pid) throws Exception {
        BasicFileAttributes attrs=Files.readAttributes(source.toPath(),BasicFileAttributes.class);
        return new JSONObject().put("name",name).put("boot",boot).put("pid",pid)
            .put("path",source.getCanonicalPath()).put("size",attrs.size())
            .put("modified",attrs.lastModifiedTime().toString());
    }

    private static boolean sameSource(JSONObject current,File source) throws IOException {
        if(!source.isFile()||!source.getCanonicalPath().equals(current.optString("path")))return false;
        BasicFileAttributes attrs=Files.readAttributes(source.toPath(),BasicFileAttributes.class);
        return attrs.size()==current.optLong("size",-1)&&attrs.lastModifiedTime().toString().equals(current.optString("modified"));
    }

    static Object appliedSource(JSONObject current, File source, String boot, String pid) throws IOException {
        if(!sameProcess(current,boot,pid)||!sameSource(current,source))return JSONObject.NULL;
        return current.optString("name","");
    }

    static Object appliedSource(String core,boolean running) throws Exception {
        if(!running)return JSONObject.NULL;
        JSONObject record=BoxManager.json(currentRecord(core));
        Object label=appliedSource(record,BoxManager.active(core),bootId(),currentPid());
        if(label!=JSONObject.NULL&&record.has("source_id")){
            try{return BoxManager.find(BoxManager.json(BoxManager.SUBS),record.getString("source_id")).getString("name");}
            catch(BoxManager.Failure missing){if(!"NOT_FOUND".equals(missing.code))throw missing;}
        }
        return label;
    }

    static void recordApplied(String core,JSONObject entry) {
        try {
            File source=BoxManager.active(core);
            if(!source.isFile())return;
            String name="",sourceId="";
            if(entry!=null){
                String selected=entry.optString("source");
                if(selected.equals("local"))name="本地配置";
                else if(selected.equals("nodes"))name="节点订阅集合";
                else try{name=BoxManager.find(BoxManager.json(BoxManager.SUBS),selected).optString("name","");sourceId=selected;}
                    catch(BoxManager.Failure missing){if(!missing.code.equals("NOT_FOUND"))throw missing;}
            }else{
                JSONObject prior=BoxManager.json(currentRecord(core));
                if(sameSource(prior,source)){
                    name=prior.optString("name");
                    sourceId=prior.optString("source_id");
                }
            }
            if(name.isEmpty())name="本地配置";
            JSONObject record=configurationIdentity(source,name,bootId(),currentPid());
            if(!sourceId.isEmpty())record.put("source_id",sourceId);
            BoxManager.save(currentRecord(core),record);
        }catch(Exception error){BoxManager.logFailure("记录当前配置来源",error.getMessage());}
    }

    static void removeLegacyHistory() throws Exception {
        if(!Files.isDirectory(BoxManager.file("backup").toPath(),LinkOption.NOFOLLOW_LINKS))return;
        try(BoxManager.Guard guard=new BoxManager.Guard("configuration",true)){
            String core=BoxManager.setting("bin_name","clash");
            if(BoxManager.PREPARING.exists())return;
            removeLegacyHistory(BoxManager.running()?core:"",bootId(),currentPid());
        }
    }

    static void removeLegacyHistory(String runningCore,String boot,String pid) throws Exception {
        for(String core:BoxManager.CORES){
            File verified=BoxManager.file("backup/verified-"+core+".json");
            if(Files.isRegularFile(verified.toPath(),LinkOption.NOFOLLOW_LINKS)){
                if(core.equals(runningCore)&&!currentRecord(core).isFile()){
                    try{
                        JSONObject current=BoxManager.json(verified).optJSONObject("current");
                        File source=BoxManager.active(core);
                        if(current!=null&&sameProcess(current,boot,pid)&&source.isFile()&&
                            current.getString("content").equals(BoxManager.read(source)))
                            BoxManager.save(currentRecord(core),configurationIdentity(source,current.optString("name"),boot,pid));
                    }catch(Exception error){BoxManager.logFailure("迁移当前配置来源",error.getClass().getSimpleName());}
                }
                Files.deleteIfExists(verified.toPath());
            }
            File legacy=BoxManager.file("backup/last-good-"+core+".conf");
            if(Files.isRegularFile(legacy.toPath(),LinkOption.NOFOLLOW_LINKS))Files.deleteIfExists(legacy.toPath());
        }
    }

    private static BoxManager.Result checkRules() throws Exception {
        return BoxManager.exec(8,BoxManager.SHELL,BoxManager.file("scripts/box.iptables").getPath(),"check");
    }

    private static JSONObject result(String state,String summary) throws Exception {
        return new JSONObject().put("state",state).put("summary",summary);
    }

    private static ThreadFactory daemonFactory(String prefix) {
        AtomicInteger seq=new AtomicInteger(1);
        return runnable->{
            Thread thread=new Thread(runnable,prefix+seq.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
    }

    static int httpHeadProbe(String url,int connectTimeoutMs,int readTimeoutMs,
                             List<HttpURLConnection> active,AtomicBoolean cancelled) throws Exception {
        if(cancelled.get()||Thread.currentThread().isInterrupted())throw new InterruptedException("cancelled");
        HttpURLConnection request=(HttpURLConnection)new URL(url).openConnection(Proxy.NO_PROXY);
        active.add(request);
        try{
            if(cancelled.get()||Thread.currentThread().isInterrupted())throw new InterruptedException("cancelled");
            request.setConnectTimeout(connectTimeoutMs);
            request.setReadTimeout(readTimeoutMs);
            request.setInstanceFollowRedirects(false);
            request.setRequestMethod("HEAD");
            return request.getResponseCode();
        }finally{
            active.remove(request);
            try{request.disconnect();}catch(Exception ignored){}
        }
    }

    private static String extractHost(String url) {
        try{
            String host=new URL(url).getHost();
            return host!=null&&!host.isEmpty()?host:url;
        }catch(Exception ignored){
            return url;
        }
    }

    private static String classifyError(Throwable error) {
        Throwable cause=error instanceof ExecutionException&&error.getCause()!=null?error.getCause():error;
        if(cause instanceof SocketTimeoutException||cause instanceof TimeoutException)return "超时";
        if(cause instanceof UnknownHostException)return "域名解析失败";
        if(cause instanceof SSLException)return "TLS 握手失败";
        if(cause instanceof ConnectException)return "连接失败";
        if(cause instanceof InterruptedException)return "超时";
        if(cause instanceof IOException)return "连接失败";
        return "连接失败";
    }

    static JSONObject raceDns(String[] hosts,long timeoutMs,DnsResolver resolver) throws Exception {
        if(hosts==null||hosts.length==0)
            return result("failed","未配置系统 DNS 测试域名。");
        ExecutorService pool=Executors.newFixedThreadPool(hosts.length,daemonFactory("box-dns-probe-"));
        ExecutorCompletionService<ProbeOutcome> completion=new ExecutorCompletionService<>(pool);
        try{
            for(String host:hosts){
                completion.submit(()->{
                    long startNs=System.nanoTime();
                    try{
                        resolver.resolve(host);
                        long elapsedMs=Math.max(0L,TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-startNs));
                        return ProbeOutcome.ok(host,0,elapsedMs);
                    }catch(Throwable error){
                        return ProbeOutcome.fail(host,classifyError(error));
                    }
                });
            }
            long deadlineNs=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            int completed=0;
            while(completed<hosts.length){
                long remainingNs=deadlineNs-System.nanoTime();
                if(remainingNs<=0L)break;
                Future<ProbeOutcome> finished=completion.poll(remainingNs,TimeUnit.NANOSECONDS);
                if(finished==null)break;
                completed++;
                ProbeOutcome outcome=finished.get();
                if(outcome.ok)
                    return result("ok","已通过 Android 系统解析 "+outcome.host+"（"+outcome.elapsedMs+"ms）。");
            }
            if(completed>=hosts.length)
                return result("failed","Android 未能解析测试域名，建议检查 ctwap 系统 DNS 或网络。");
            return result("unknown","系统 DNS 解析未在时限内完成，建议检查 ctwap 系统 DNS 或网络。");
        }finally{
            pool.shutdownNow();
        }
    }

    static JSONObject raceHttp(String[] urls,long raceTimeoutMs,int connectTimeoutMs,int readTimeoutMs,
                               String label,String failHint,HttpProbe probe) throws Exception {
        if(urls==null||urls.length==0)
            return result("failed",label+"探测站点列表为空。"+failHint);
        ExecutorService pool=Executors.newFixedThreadPool(urls.length,daemonFactory("box-http-probe-"));
        ExecutorCompletionService<ProbeOutcome> completion=new ExecutorCompletionService<>(pool);
        CopyOnWriteArrayList<HttpURLConnection> active=new CopyOnWriteArrayList<>();
        AtomicBoolean cancelled=new AtomicBoolean(false);
        Set<String> reasons=new LinkedHashSet<>();
        try{
            for(String url:urls){
                completion.submit(()->{
                    String host=extractHost(url);
                    long startNs=System.nanoTime();
                    try{
                        int status=probe.probe(url,connectTimeoutMs,readTimeoutMs,active,cancelled);
                        long elapsedMs=Math.max(0L,TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-startNs));
                        if(status>=100&&status<=599)return ProbeOutcome.ok(host,status,elapsedMs);
                        return ProbeOutcome.fail(host,"响应无效");
                    }catch(Throwable error){
                        return ProbeOutcome.fail(host,classifyError(error));
                    }
                });
            }
            long deadlineNs=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(raceTimeoutMs);
            int completed=0;
            boolean timedOut=false;
            while(completed<urls.length){
                long remainingNs=deadlineNs-System.nanoTime();
                if(remainingNs<=0L){timedOut=true;break;}
                Future<ProbeOutcome> finished=completion.poll(remainingNs,TimeUnit.NANOSECONDS);
                if(finished==null){timedOut=true;break;}
                completed++;
                ProbeOutcome outcome=finished.get();
                if(outcome.ok)
                    return result("ok","已连通 "+outcome.host+"（HTTP "+outcome.status+"，"+outcome.elapsedMs+"ms）。");
                if(outcome.reason!=null&&!outcome.reason.isEmpty())reasons.add(outcome.reason);
            }
            if(timedOut)reasons.add("超时");
            if(reasons.isEmpty())reasons.add("连接失败");
            return result("failed",label+"探测站点均未连通（"+String.join(" / ",reasons)+"）。"+failHint);
        }finally{
            cancelled.set(true);
            for(HttpURLConnection conn:active){
                try{conn.disconnect();}catch(Exception ignored){}
            }
            pool.shutdownNow();
        }
    }

    static JSONObject summarizeConnection(JSONObject domestic,JSONObject overseas) throws Exception {
        String domState=domestic==null?"unknown":domestic.optString("state","unknown");
        String ovsState=overseas==null?"unknown":overseas.optString("state","unknown");
        if("ok".equals(domState)&&"ok".equals(ovsState))
            return result("ok","国内与海外探测均已连通。");
        if("ok".equals(domState))
            return result("failed","国内已连通，但海外探测未连通；请检查当前代理节点。");
        if("ok".equals(ovsState))
            return result("unknown","海外已连通，但国内探测未连通；请检查本机网络或直连分流设置。");
        if("skipped".equals(domState)&&"skipped".equals(ovsState))
            return result("skipped","未测试。");
        return result("failed","国内与海外探测站点均未连通。");
    }

    private static JSONObject awaitGroup(Future<JSONObject> future,long deadlineNs,String label,String failHint) throws Exception {
        long remainingNs=Math.max(1L,deadlineNs-System.nanoTime());
        try{
            return future.get(remainingNs,TimeUnit.NANOSECONDS);
        }catch(TimeoutException error){
            future.cancel(true);
            return result("failed",label+"探测站点均未连通（超时）。"+failHint);
        }catch(ExecutionException error){
            return result("failed",label+"探测站点均未连通（"+classifyError(error)+"）。"+failHint);
        }
    }

    static JSONObject runNetworkProbes(JSONObject out,String[] dnsHosts,String[] domesticUrls,String[] overseasUrls,
                                       long dnsTimeoutMs,long httpRaceTimeoutMs,int connectTimeoutMs,int readTimeoutMs,
                                       DnsResolver dnsResolver,HttpProbe httpProbe) throws Exception {
        JSONObject dns=raceDns(dnsHosts,dnsTimeoutMs,dnsResolver);
        out.put("dns",dns);
        String dnsState=dns.getString("state");
        if(!"ok".equals(dnsState)){
            if("failed".equals(dnsState)){
                out.put("domestic",result("skipped","域名无法解析，未发起国内连通测试。"));
                out.put("overseas",result("skipped","域名无法解析，未发起海外连通测试。"));
                out.put("connection",result("skipped","域名无法解析，未发起 HTTPS 连接。"));
            }else{
                out.put("domestic",result("skipped","尚未完成域名解析，未发起国内连通测试。"));
                out.put("overseas",result("skipped","尚未完成域名解析，未发起海外连通测试。"));
                out.put("connection",result("skipped","尚未完成域名解析。"));
            }
            return out;
        }
        ExecutorService groupPool=Executors.newFixedThreadPool(2,daemonFactory("box-conn-group-"));
        try{
            Future<JSONObject> domesticFuture=groupPool.submit(()->raceHttp(
                domesticUrls,httpRaceTimeoutMs,connectTimeoutMs,readTimeoutMs,
                "国内","请检查本机网络或直连分流设置。",httpProbe));
            Future<JSONObject> overseasFuture=groupPool.submit(()->raceHttp(
                overseasUrls,httpRaceTimeoutMs,connectTimeoutMs,readTimeoutMs,
                "海外","可能是当前代理节点异常或延迟过高。",httpProbe));
            long groupDeadlineNs=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(httpRaceTimeoutMs+1000L);
            JSONObject domestic=awaitGroup(domesticFuture,groupDeadlineNs,"国内","请检查本机网络或直连分流设置。");
            JSONObject overseas=awaitGroup(overseasFuture,groupDeadlineNs,"海外","可能是当前代理节点异常或延迟过高。");
            return out.put("domestic",domestic).put("overseas",overseas)
                .put("connection",summarizeConnection(domestic,overseas));
        }finally{
            groupPool.shutdownNow();
        }
    }

    static JSONObject connectionTest() throws Exception {
        JSONObject out=new JSONObject().put("targets",new JSONObject()
            .put("dns",new JSONArray(Arrays.asList(DNS_HOSTS)))
            .put("domestic",new JSONArray(Arrays.asList(DOMESTIC_URLS)))
            .put("overseas",new JSONArray(Arrays.asList(OVERSEAS_URLS))));
        if(!BoxManager.running())return out
            .put("forwarding",result("skipped","代理未启动。请先启动代理。"))
            .put("dns",result("skipped","未测试。"))
            .put("domestic",result("skipped","未测试。"))
            .put("overseas",result("skipped","未测试。"))
            .put("connection",result("skipped","未测试。"));
        try{
            BoxManager.Result check=checkRules();
            if(check.code==0)out.put("forwarding",result("ok","转发规则检查通过。"));
            else if(BoxManager.checkBusy(check))out.put("forwarding",result("unknown","防火墙正在更新，稍后可重试。"));
            else out.put("forwarding",result("failed","转发检查未通过，请查看网络诊断。"));
        }catch(BoxManager.Failure error){
            if(!error.code.equals("TIMEOUT"))throw error;
            out.put("forwarding",result("unknown","检查转发规则超时。"));
        }
        if(!out.getJSONObject("forwarding").getString("state").equals("ok"))
            return out.put("dns",result("skipped","转发尚未确认，未发送查询。"))
                .put("domestic",result("skipped","转发尚未确认，未发起国内连通测试。"))
                .put("overseas",result("skipped","转发尚未确认，未发起海外连通测试。"))
                .put("connection",result("skipped","转发尚未确认，未发起连接。"));
        if(!TEST_RUNNING.compareAndSet(false,true))
            return out.put("dns",result("unknown","上一轮检查尚未结束，请稍后再试。"))
                .put("domestic",result("skipped","未重复发起测试。"))
                .put("overseas",result("skipped","未重复发起测试。"))
                .put("connection",result("skipped","未重复发起连接。"));
        try{
            return runNetworkProbes(out,DNS_HOSTS,DOMESTIC_URLS,OVERSEAS_URLS,
                DNS_TIMEOUT_MS,HTTP_RACE_TIMEOUT_MS,HTTP_CONNECT_TIMEOUT_MS,HTTP_READ_TIMEOUT_MS,
                InetAddress::getAllByName,BoxActivation::httpHeadProbe);
        }finally{
            TEST_RUNNING.set(false);
        }
    }
}
