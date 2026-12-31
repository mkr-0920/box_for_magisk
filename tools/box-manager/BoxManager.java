import org.json.*;
import org.snakeyaml.engine.v2.api.*;
import org.snakeyaml.engine.v2.common.FlowStyle;
import org.snakeyaml.engine.v2.schema.CoreSchema;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;
import android.system.Os;
import android.system.StructStat;
import java.io.*;
import java.net.*;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;

/** Module operations and CLI entry point. BoxDaemon owns the root-only IPC endpoint. */
public final class BoxManager {
    static final File ROOT = new File(env("BOX_ROOT", "/data/adb/box"));
    static final File MODULE = new File(env("BOX_MODULE", "/data/adb/modules/box_for_root"));
    static final String SHELL = env("BOX_SHELL", "/system/bin/sh");
    static final File SUBS = file("subscriptions.json"), PROFILES = file("profiles.json");
    static final File RUNTIME = file("clash/.box-runtime.yaml");
    static final File PREPARING = file("run/preparing.json"), PREVIOUS = file("run/preparing.prev");
    static final int CONFIG_LIMIT = 32*1024*1024;
    static final Set<String> CORES = new HashSet<>(Arrays.asList("clash","sing-box","xray","v2fly","hysteria"));
    static final Set<String> BOOLS = new HashSet<>(Arrays.asList("auto_start","manager_service_control","ipv6","enable_network_service_control","use_module_on_wifi_disconnect","use_module_on_wifi","use_module_on_ctwap_only","use_ssid_matching","inotify_log_enabled","cgroup_memcg","cgroup_cpuset","cgroup_blkio"));
    static final Set<String> STRINGS = new HashSet<>(Arrays.asList("bin_name","network_mode","xclash_option","use_wifi_list_mode","tproxy_port","redir_port","memcg_limit","allow_cpu","weight"));
    static final Set<String> LOG_FILES = new HashSet<>(Arrays.asList("runs.log","box_service.log","netswitch.log","ctwap-dns.log","clash.log","sing-box.log","manager-error.log","daemon/daemon.log"));
    static class Failure extends Exception { final String code; Failure(String code,String text){super(text);this.code=code;} }
    static class Result { final int code; final String text; Result(int c,String t){code=c;text=t;} }
    static class Guard implements AutoCloseable {
        final RandomAccessFile fd; final FileLock lock;
        Guard(String name, boolean wait) throws Exception {
            File f=file("run/"+name+".lock"); f.getParentFile().mkdirs(); fd=new RandomAccessFile(f,"rw");
            FileLock got=wait?fd.getChannel().lock():fd.getChannel().tryLock();
            if(got==null){fd.close();throw new Failure("BUSY","已有操作正在执行，请稍后重试");} lock=got;
        }
        public void close() throws IOException {lock.release();fd.close();}
    }
    public static void main(String[] args) {
        boolean completionPipe=args.length>0&&args[0].equals("worker")&&
            "1".equals(System.getenv(BoxDaemon.WORKER_COMPLETION_ENV));
        try {
            if(args.length==0)throw new Failure("INPUT","缺少操作名称");
            if(args[0].equals("worker")){
                worker(validId(args[1]));
                if(completionPipe){
                    System.out.write(BoxDaemon.WORKER_COMPLETE);
                    System.out.flush();
                }
                System.exit(0);
                return;
            }
            if(args[0].equals("daemon-run")){BoxDaemon.serve();System.exit(0);return;}
            JSONObject input=args.length>1&&!args[1].isEmpty()?new JSONObject(new String(Base64.getDecoder().decode(args[1]),StandardCharsets.UTF_8)):new JSONObject();
            JSONObject response=BoxDaemon.route(args[0],input);
            System.out.println(response);
            if(!response.getBoolean("ok"))System.exit(1);
        } catch(Throwable e) {
            try {(completionPipe?System.err:System.out).println(failure(e));}catch(Exception ignored){}
            System.exit(1);
        }
    }
    static JSONObject failure(Throwable e) throws JSONException {
        String summary=userMessage(e,false);
        return new JSONObject().put("ok",false).put("error",new JSONObject()
            .put("code",e instanceof Failure?((Failure)e).code:"ERROR")
            .put("message",summary).put("summary",summary));
    }
    static void logFailure(String context,String detail) {
        if(detail==null||detail.isEmpty())return;
        // Keep the most recent failure separately from the interactive response.
        try {
            String log=safe(detail);
            atomic(file("run/manager-error.log"),new Date()+" "+context+"\n"+
                log.substring(Math.max(0,log.length()-4000))+"\n",0600);
        } catch(Exception ignored){ /* Keeping a diagnostic must not hide the original error. */ }
    }
    static String userMessage(Throwable error,boolean subscription) {
        if(error instanceof Failure)return safe(error.getMessage());
        logFailure(error.getClass().getSimpleName(),error.getMessage());
        if(subscription){
            if(error instanceof SocketTimeoutException)return "订阅服务器响应超时，请检查网络后重试。";
            if(error instanceof UnknownHostException||error instanceof ConnectException)
                return "无法连接订阅服务器，请检查网络和订阅地址。";
            if(error instanceof javax.net.ssl.SSLException)return "无法建立安全连接，请检查订阅地址和手机时间。";
            if(error instanceof JSONException)return "下载的订阅格式不正确，请确认订阅类型。";
            return "无法获取或保存订阅，请检查网络后重试。";
        }
        return "未能完成操作。请刷新确认状态，仍失败可在「日志与诊断」查看详情。";
    }
    static String env(String key,String fallback){String s=System.getenv(key);return s==null||s.isEmpty()?fallback:s;}
    static File file(String path){return new File(ROOT,path);}
    static String id(){return "b_"+UUID.randomUUID().toString().replace("-","");}
    static String validId(String id) throws Failure {if(!id.matches("b_[a-f0-9]{32}"))throw new Failure("INPUT","无效的记录 ID");return id;}
    static String core(String s) throws Failure {if(!CORES.contains(s))throw new Failure("INPUT","不支持的内核");return s;}
    static String read(File f) throws IOException {if(!f.isFile())return "";if(f.length()>CONFIG_LIMIT)throw new IOException("文件过大");return new String(bytes(f),StandardCharsets.UTF_8);}
    static byte[] bytes(File f) throws IOException {try(InputStream in=new FileInputStream(f);ByteArrayOutputStream out=new ByteArrayOutputStream()){byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);return out.toByteArray();}}
    static JSONObject json(File f) throws Exception {String s=read(f);return s.isEmpty()?new JSONObject():new JSONObject(s);}
    static void atomic(File f,String s,int mode) throws Exception {
        f.getParentFile().mkdirs();File tmp=File.createTempFile(".box-",".tmp",f.getParentFile());
        try {
            try(FileOutputStream out=new FileOutputStream(tmp)){out.write(s.getBytes(StandardCharsets.UTF_8));out.getFD().sync();}
            if(f.exists()){StructStat stat=Os.stat(f.getPath());Os.chmod(tmp.getPath(),stat.st_mode&0777);Os.chown(tmp.getPath(),stat.st_uid,stat.st_gid);}else Os.chmod(tmp.getPath(),mode);
            if(!tmp.renameTo(f))throw new IOException("无法提交文件");
        }finally{tmp.delete();}
    }
    static void save(File f,JSONObject j) throws Exception {atomic(f,j.toString(2)+"\n",0600);}
    static String safe(String text){return text.replaceAll("(?i)https?://[^\\s\"'<>]+","[订阅地址]").replaceAll("(?i)(token|password|secret|authorization)[=:][^\\s,]+","$1=***").replaceAll("\\u001B\\[[0-9;]*[a-zA-Z]","");}
    static String digest(String text) throws Exception {byte[] b=MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));StringBuilder s=new StringBuilder();for(byte x:b)s.append(String.format(Locale.ROOT,"%02x",x&255));return s.toString();}
    static String commandPath(){
        return file("bin").getPath()+":/data/adb/magisk:/data/adb/ksu/bin:/data/adb/ap/bin:"+env("PATH","/system/bin");
    }
    static Result exec(int seconds,String...args) throws Exception {
        ProcessBuilder builder=new ProcessBuilder(args).redirectErrorStream(true);
        builder.environment().put("PATH",commandPath());
        Process p=builder.start();ByteArrayOutputStream out=new ByteArrayOutputStream();
        Thread reader=new Thread(()->{try(InputStream in=p.getInputStream()){byte[] buf=new byte[4096];int n;while((n=in.read(buf))!=-1){synchronized(out){if(out.size()<262144)out.write(buf,0,Math.min(n,262144-out.size()));}}}catch(IOException ignored){}});reader.start();
        if(!p.waitFor(seconds,TimeUnit.SECONDS)){p.destroyForcibly();reader.join(1000);throw new Failure("TIMEOUT","操作超时，请先刷新确认结果，再决定是否重试。");}
        reader.join(1000);return new Result(p.exitValue(),new String(out.toByteArray(),StandardCharsets.UTF_8).trim());
    }
    static Result script(String name,String...args) throws Exception {List<String> list=new ArrayList<>(Arrays.asList(SHELL,file("scripts/"+name).getPath()));list.addAll(Arrays.asList(args));return exec(240,list.toArray(new String[0]));}
    static final Pattern FREEZER=Pattern.compile("(?m)^BOX_FREEZER: (\\w+)");
    static String freezerState(Result check){
        if(check.code==0)return "none";
        Matcher marker=FREEZER.matcher(check.text);
        if(!marker.find())return "none";
        switch(marker.group(1)){
            case "frozen":return "frozen";
            case "inherited":return "inherited";
            default:return "unreadable";
        }
    }
    static boolean checkBusy(Result check){
        return check.code==75&&check.text.startsWith("BOX_XTABLES_BUSY:");
    }
    static JSONObject healthFields(boolean alive,Result check) throws Exception {
        BoxDaemon.recordHealth(alive,check);
        return new JSONObject().put("running",alive).put("healthy",alive&&check.code==0)
            .put("check_busy",alive&&checkBusy(check))
            .put("freezer_state",alive?freezerState(check):"none");
    }
    static void require(Result r,String message) throws Failure {
        if(r.code==0)return;
        logFailure(message,r.text);
        if(FREEZER.matcher(r.text).find())
            throw new Failure("BOX_FREEZER",message+"：无法确认进程已脱离管理器冻结组，请检查 root 权限后重试。");
        throw new Failure("COMMAND",message+"。请在「日志与诊断」查看详情。");
    }
    static boolean running() {try{return script("box.tool","service-state").text.equals("running");}catch(Exception e){return false;}}
    static boolean moduleEnabled(){return MODULE.isDirectory()&&!new File(MODULE,"disable").exists()&&!new File(MODULE,"remove").exists()&&!file("run/manager-suspended.json").exists();}
    static String setting(String key,String fallback) throws Exception {
        Matcher m=Pattern.compile("(?m)^\\s*"+Pattern.quote(key)+"\\s*=\\s*(.*)$").matcher(read(file("settings.ini")));
        if(!m.find())return fallback;String raw=m.group(1).trim();
        List<String> words=shellWords(raw);return words.size()==1?words.get(0):fallback;
    }
    // Literal shell words only: never source settings.ini for management reads.
    static List<String> shellWords(String raw) {
        List<String> list=new ArrayList<>();StringBuilder word=new StringBuilder();char quote=0;boolean started=false;
        for(int i=0;i<raw.length();i++){char c=raw.charAt(i);if(quote!=0){if(c==quote)quote=0;else if(c=='\\'&&quote=='"'&&i+1<raw.length())word.append(raw.charAt(++i));else word.append(c);started=true;}
            else if(c=='\''||c=='"'){quote=c;started=true;}else if(c=='#')break;else if(c=='('||c==')'||Character.isWhitespace(c)){if(started){list.add(word.toString());word.setLength(0);started=false;}}
            else if(c=='$'||c=='`'||c==';'||c=='&'||c=='|')return Collections.emptyList();else if(c=='\\'&&i+1<raw.length()){word.append(raw.charAt(++i));started=true;}else{word.append(c);started=true;}}
        if(quote!=0)return Collections.emptyList();if(started)list.add(word.toString());return list;
    }
    static List<String> arraySetting(String key) throws Exception {Matcher m=Pattern.compile("(?m)^\\s*"+Pattern.quote(key)+"\\s*=\\s*(.*)$").matcher(read(file("settings.ini")));return m.find()?shellWords(m.group(1)):Collections.emptyList();}
    static String shellQuote(String s){return "'"+s.replace("'","'\\''")+"'";}
    static String configName(String c) throws Exception {
        String key=c.equals("clash")?"name_clash_config":c.equals("sing-box")?"name_sing_config":c.equals("xray")?"name_xray_config":c.equals("v2fly")?"name_v2fly_config":"name_hysteria_config";
        String name=setting(key,c.equals("clash")||c.equals("hysteria")?"config.yaml":"config.json");
        // Android filenames may contain Unicode, spaces and punctuation.
        // Reject path components and controls, rather than requiring ASCII.
        boolean invalid=name.isEmpty()||name.equals(".")||name.equals("..")||name.indexOf('/')>=0||name.indexOf('\\')>=0;
        for(int i=0;i<name.length();i++)if(Character.isISOControl(name.charAt(i)))invalid=true;
        if(invalid||name.equals(RUNTIME.getName()))throw new Failure("CONFIG",key+" 必须是当前内核目录内的单个文件名，不能含路径、控制字符或运行配置名");
        return name;
    }
    static File active(String c) throws Exception {return file(c+"/"+configName(c));}
    static File binary(String c) throws Exception {File b=file("bin/"+c);if(c.equals("clash")&&!b.canExecute())b=file("bin/xclash/"+setting("xclash_option","mihomo"));return b;}
    static String yq() throws Failure {for(String p:new String[]{file("bin/yq").getPath(),"/system/bin/yq"})if(new File(p).canExecute())return p;throw new Failure("DEPENDENCY","缺少 yq，请到设置 → 依赖工具安装");}

    static JSONObject toolsStatus() throws Exception {
        return new JSONObject().put("yq",toolStatus("yq")).put("curl",toolStatus("curl"));
    }

    static JSONObject toolStatus(String name) throws Exception {
        File bundled=file("bin/"+name), binary=null;
        if(bundled.canExecute())binary=bundled;
        else if(name.equals("yq")){
            File system=new File("/system/bin/yq");
            if(system.canExecute())binary=system;
        }else{
            for(String dir:commandPath().split(":")){
                File candidate=new File(dir,name);
                if(!dir.isEmpty()&&candidate.isFile()&&candidate.canExecute()){
                    binary=candidate;
                    break;
                }
            }
        }
        JSONObject status=new JSONObject().put("bundled",bundled.exists()).put("state","missing");
        if(binary==null)return bundled.exists()?status.put("state","unusable"):status;
        status.put("origin",binary.equals(bundled)?"box":"system");
        try{
            Result check=exec(3,binary.getPath(),"--version");
            if(check.code!=0)return status.put("state","unusable");
            String first=check.text.split("\n",2)[0];
            Matcher version=Pattern.compile("(?:^|\\s)(v?\\d+(?:\\.\\d+)+(?:[-.][a-zA-Z0-9]+)*)(?=\\s|$)").matcher(first);
            if(version.find())status.put("version",version.group(1));
            return status.put("state","available");
        }catch(IOException|Failure error){
            return status.put("state","unusable");
        }
    }
    // Keep structured data off the bounded command/log stream. CoreSchema supports
    // YAML merge keys and leaves common proxy names such as "ON" and "NO" as strings.
    @SuppressWarnings("unchecked")
    static Map<String,Object> loadYaml(String raw) throws Failure {
        LoadSettings settings=LoadSettings.builder().setSchema(new CoreSchema())
            .setAllowDuplicateKeys(false).setCodePointLimit(CONFIG_LIMIT).build();
        try {
            Object data=new Load(settings).loadFromString(raw);
            if(data instanceof Map)return (Map<String,Object>)data;
            if(data==null){
                for(String line:raw.split("\n"))if(!line.trim().isEmpty()&&!line.trim().startsWith("#"))
                    throw new Failure("FORMAT","配置格式无效");
                return new LinkedHashMap<>();
            }
        } catch(YamlEngineException e) {
            throw new Failure("FORMAT","无法解析 YAML，请检查缩进、重复字段和锚点");
        }
        throw new Failure("FORMAT","需要完整配置或带 proxies 的节点订阅");
    }
    static String dumpYaml(Map<String,Object> data) throws Failure {
        DumpSettings settings=DumpSettings.builder().setSchema(new CoreSchema())
            .setDefaultFlowStyle(FlowStyle.BLOCK).setSplitLines(false).build();
        String text=new Dump(settings).dumpToString(data);
        if(text.getBytes(StandardCharsets.UTF_8).length>CONFIG_LIMIT)throw new Failure("LIMIT","生成的配置过大");
        return text;
    }

    static boolean mihomo(String c) throws Exception {
        return c.equals("clash")&&setting("xclash_option","mihomo").equals("mihomo");
    }
    static JSONObject defaultSchedule() throws Exception {return new JSONObject().put("enabled",false).put("cron","0 0,6,12,18 * * *").put("auto_apply",true).put("geo",false).put("next_at",0).put("retry_count",0);}
    static void initialize() throws Exception {
        if(!file("settings.ini").isFile())throw new Failure("INSTALL","没有找到模块设置，请先安装模块");
        try(Guard g=new Guard("metadata",true)){
            if(!SUBS.isFile()){
                JSONObject db=new JSONObject().put("version",1).put("revision",1).put("sources",new JSONArray()).put("schedule",defaultSchedule());JSONArray sources=db.getJSONArray("sources");JSONObject selected=new JSONObject();
                List<String> urls=arraySetting("subscription_url_clash"),names=arraySetting("name_provide_clash_config");boolean full=setting("renew","false").equals("true");
                for(int i=0;i<urls.size();i++){String url=urls.get(i);if(url.startsWith("http://127.0.0.1:12345/api/file/"))continue;JSONObject source=new JSONObject().put("id",id()).put("name",i<names.size()?names.get(i):"导入订阅 "+(i+1)).put("url",url).put("core","clash").put("kind",full?"full":"nodes").put("enabled",full?i==0:i<names.size()).put("auto",true).put("state","new");sources.put(source);if(full&&i==0)selected.put("clash",source.getString("id"));if(i>=names.size()&&!full)source.put("message","旧地址与文件名数量不匹配，请编辑确认");}
                String sing=setting("subscription_url_singbox","");if(!sing.isEmpty()&&!sing.startsWith("http://127.0.0.1:12345/api/file/")){JSONObject s=new JSONObject().put("id",id()).put("name","sing-box 订阅").put("url",sing).put("core","sing-box").put("kind","full").put("enabled",true).put("auto",true).put("state","new");sources.put(s);selected.put("sing-box",s.getString("id"));}
                JSONObject schedule=db.getJSONObject("schedule");schedule.put("enabled",setting("run_crontab","false").equals("true")&&(setting("update_subscription","false").equals("true")||setting("update_geo","false").equals("true"))).put("geo",setting("update_geo","false").equals("true"));String cron=setting("interva_update","0 0,6,12,18 * * *");try{next(cron,System.currentTimeMillis());schedule.put("cron",cron);}catch(Exception ignored){schedule.put("enabled",false).put("message","旧更新计划无效，请重新设置");}schedule.put("next_at",next(schedule.getString("cron"),System.currentTimeMillis()));
                save(SUBS,db);if(!PROFILES.exists())save(PROFILES,new JSONObject().put("active_full",selected).put("pending",new JSONObject()).put("network_pending",false));
            }
            if(!PROFILES.exists())save(PROFILES,new JSONObject().put("active_full",new JSONObject()).put("pending",new JSONObject()).put("network_pending",false));
        }
    }
    static JSONObject config() throws Exception {JSONObject out=new JSONObject();for(String k:BOOLS)out.put(k,setting(k,k.equals("auto_start")||k.equals("manager_service_control")?"true":"false").equals("true"));for(String k:STRINGS)out.put(k,setting(k,k.equals("bin_name")?"clash":k.equals("network_mode")?"tproxy":k.equals("xclash_option")?"mihomo":k.equals("use_wifi_list_mode")?"blacklist":""));out.put("wifi_ssids_list",new JSONArray(arraySetting("wifi_ssids_list")));return out;}
    static JSONObject dispatch(String op,JSONObject in) throws Exception {
        if(!op.equals("resume"))initialize();
        switch(op){
            case "request.begin":{String requestId=id();atomic(file("run/requests/"+requestId),"",0600);return new JSONObject().put("id",requestId);}
            case "request.append":{
                File request=file("run/requests/"+validId(in.getString("id")));String chunk=in.getString("chunk");if(!request.isFile()||request.length()+chunk.length()>12*1024*1024||chunk.length()>50000||!chunk.matches("[a-zA-Z0-9+/=]*"))throw new Failure("INPUT","配置传输无效或内容过大");try(FileOutputStream out=new FileOutputStream(request,true)){out.write(chunk.getBytes(StandardCharsets.US_ASCII));}return new JSONObject().put("written",true);}
            case "request.finish":{
                File request=file("run/requests/"+validId(in.getString("id")));String operation=in.getString("operation");if(operation.startsWith("request.")||!operation.matches("[a-z][a-z.-]*"))throw new Failure("INPUT","无效操作");try{JSONObject payload=new JSONObject(new String(Base64.getDecoder().decode(read(request)),StandardCharsets.UTF_8));return BoxDaemon.execute(operation,payload);}finally{request.delete();}}
            case "request.abort":{file("run/requests/"+validId(in.getString("id"))).delete();return new JSONObject().put("aborted",true);}
            case "init":return new JSONObject().put("initialized",true);
            case "resume":if(file("run/manager-suspended.json").exists()&&!file("run/manager-suspended.json").delete())throw new Failure("WRITE","无法恢复后台任务");return new JSONObject().put("resumed",true);
            case "status":{
                JSONObject cfg=config(),profile=json(PROFILES),db=json(SUBS),sched=db.getJSONObject("schedule");String c=cfg.getString("bin_name");JSONObject capabilities=new JSONObject().put("yq",false).put("core_installed",binary(c).canExecute());try{yq();capabilities.put("yq",true);}catch(Exception ignored){}
                String version="未安装";if(binary(c).canExecute()){try{Result r=exec(10,binary(c).getPath(),c.equals("clash")?"-v":"version");version=safe(r.text.split("\n")[0]);}catch(Exception e){version="版本查询失败";}}
                boolean alive=running();
                Result health=alive?script("box.iptables","check"):null;
                boolean schedulerActive=sched.optBoolean("enabled")&&System.currentTimeMillis()-json(file("run/scheduler/status.json")).optLong("heartbeat")<90000;
                JSONObject entry=pendingEntry(c,profile,db);
                return healthFields(alive,health).put("network_pending",profile.optBoolean("network_pending")).put("module_enabled",moduleEnabled()).put("core",c).put("version",version).put("config",cfg).put("pending",entry!=null||profile.optBoolean("network_pending")).put("schedule",sched).put("scheduler_running",schedulerActive).put("capabilities",capabilities).put("jobs",listJobs(8))
                    .put("readiness",BoxActivation.readiness(capabilities.getBoolean("core_installed"),entry==null?active(c):candidateFile(entry)))
                    .put("applied_mode",JSONObject.wrap(BoxActivation.appliedMode(alive)))
                    .put("applied_source",BoxActivation.appliedSource(c,alive))
                    .put("network_summary",networkSummary())
                    .put("core_telemetry",coreTelemetry(alive,c));}
            case "subscriptions":{
                try(Guard g=new Guard("metadata",true)){
                    return subscriptions(json(SUBS),json(PROFILES));
                }
            }
            case "source.save":{JSONObject saved=saveSource(in);cleanup();return saved;}
            case "source.delete":{JSONObject deleted=deleteSource(in.getString("id"));cleanup();return deleted;}
            case "source.select":{JSONObject selected=selectSource(in);cleanup();return selected;}
            case "subscription.add":return queueSubscriptionImport(in,"subscription-add");
            case "subscription.preview":return queueSubscriptionImport(in,"subscription-preview");
            case "subscription.confirm":{JSONObject confirmed=confirmSubscription(in);cleanup();return confirmed;}
            case "schedule.save":{
                JSONObject s;
                try(Guard g=new Guard("metadata",true)){
                    JSONObject db=json(SUBS);
                    s=db.getJSONObject("schedule");
                    String cron=in.optString("cron",s.getString("cron"));
                    long due=next(cron,System.currentTimeMillis());
                    s.put("cron",cron).put("enabled",in.optBoolean("enabled",s.getBoolean("enabled")))
                        .put("auto_apply",in.optBoolean("auto_apply",s.getBoolean("auto_apply")))
                        .put("geo",in.optBoolean("geo",s.optBoolean("geo"))).put("next_at",due)
                        .put("retry_count",0).put("retry_at",0);
                    save(SUBS,db);
                }
                return s;
            }
            case "tools.status":return toolsStatus();
            case "config.get":return config();
            case "config.save":return saveConfig(in);
            case "ctwap.status":return ctwapStatus(script("ctwap-dns.sh","--status"));
            case "ctwap.save":{
                String addresses=ctwapAddresses(in.getString("primary"),in.optString("secondary"));
                atomic(file("ctwap-dns.conf"),addresses+"\n",0600);
                return new JSONObject().put("saved",true);
            }
            case "ctwap.apply":{
                String network=in.getString("network");
                if(!network.matches("[0-9a-f-]{36}:[0-9]+:[a-zA-Z0-9_.-]+"))
                    throw new Failure("INPUT","请刷新当前网络状态后再试。");
                if(in.has("primary")){
                    String addresses=ctwapAddresses(in.getString("primary"),in.optString("secondary"));
                    atomic(file("ctwap-dns.conf"),addresses+"\n",0600);
                }
                return ctwapStatus(script("ctwap-dns.sh","--apply-saved",network,in.optString("replace")));
            }
            case "filter.get":return new JSONObject().put("packages",read(file("package.list.cfg"))).put("interfaces",read(file("ap.list.cfg"))).put("gids",read(file("gid.list.cfg")));
            case "filter.save":return saveFilter(in);
            case "apps":{Result r=exec(30,"pm","list","packages","-U");require(r,"无法读取应用列表");return new JSONObject().put("packages",r.text);}
            case "config.read":{
                String c=setting("bin_name","clash");
                File source=active(c);
                return new JSONObject().put("core",c).put("content",read(source))
                    .put("exists",BoxActivation.readiness(true,source).equals("ready"))
                    .put("pending",pendingEntry(c,json(PROFILES),json(SUBS))!=null);
            }
            case "config.delete":return deleteCurrentConfig();
            case "config.discard":return discardPendingConfig();
            case "config.stage":return stageContent(in);
            case "profiles":{
                JSONArray items=new JSONArray();File[] files=file("profiles/saved").listFiles((d,n)->n.matches("b_[a-f0-9]{32}\\.json"));if(files!=null)for(File f:files){JSONObject p=json(f);p.remove("content");items.put(p);}return new JSONObject().put("profiles",items);}
            case "profile.save":return saveProfile(in);
            case "profile.stage":{
                JSONObject p=json(file("profiles/saved/"+validId(in.getString("id"))+".json"));if(!p.getString("core").equals(setting("bin_name","clash")))throw new Failure("INPUT","请先停止服务并切换到档案对应的内核");return stageContent(p);}
            case "profile.delete":{
                File f=file("profiles/saved/"+validId(in.getString("id"))+".json");if(!f.delete())throw new Failure("NOT_FOUND","配置档案不存在");
                cleanup();
                return new JSONObject().put("deleted",true);}
            case "guard-start":{
                if(file("run/manager-suspended.json").exists())throw new Failure("BUSY","模块正在升级，完成后再启动服务");
                JSONArray jobs=listJobs(60);for(int i=0;i<jobs.length();i++){JSONObject job=jobs.getJSONObject(i);if(job.optString("type").equals("maintenance")&&job.optString("state").equals("running")&&!job.optString("stage").equals("queued")){JSONObject input=json(file("run/jobs/"+job.getString("id")+".json")).getJSONObject("input");if(Arrays.asList("upkernel","kernel-rollback").contains(input.optString("action")))throw new Failure("BUSY","内核维护正在进行，完成后才能启动服务");}}return new JSONObject().put("allowed",true);}
            case "prepare":applyPending(false);return new JSONObject().put("prepared",true);
            case "reload":return new JSONObject().put("reloaded",applyPending(true,null,false));
            case "geo-reload":{
                try(Guard guard=new Guard("configuration",true)){
                    if(PREPARING.exists()||!running()||!RUNTIME.isFile())
                        throw new Failure("SERVICE","请在内核运行后重载 Geo 数据");
                    reloadRuntime(RUNTIME);
                    return new JSONObject().put("reloaded",true);
                }}
            case "started":case "start-failed":{
                boolean started=op.equals("started");
                if(started&&!running())throw new Failure("SERVICE","内核未运行");
                try(Guard guard=new Guard("configuration",true)){finishStart(started);}
                cleanup();
                return new JSONObject().put("started",started);}
            case "service":return service(in.getString("action"));
            case "connection.test":return BoxActivation.connectionTest();
            case "update":return enqueue("subscription",in);
            case "maintenance":return enqueue("maintenance",in);
            case "jobs":return new JSONObject().put("jobs",listJobs(60));
            case "job":{
                JSONObject job=json(file("run/jobs/"+validId(in.getString("id"))+".json"));
                if(Arrays.asList("subscription-preview","subscription-add").contains(job.optString("type"))){
                    job.remove("input");
                    job.remove("settings_hash");
                    job.remove("preview_basis");
                }
                return job;
            }
            case "job.cancel":{try(Guard g=new Guard("metadata",true)){File f=file("run/jobs/"+validId(in.getString("id"))+".json");JSONObject j=json(f);if(!Arrays.asList("queued","download").contains(j.optString("stage")))throw new Failure("BUSY","正在校验或提交配置，暂不能取消");atomic(file("run/jobs/"+j.getString("id")+".cancel"),"cancel\n",0600);return j.put("cancel_requested",true);}}
            case "diagnostics":return diagnostics();
            case "logs":return logView(in.optString("name","runs.log"));
            case "logs.clear":return clearLog(in.optString("name",""));
            case "backup.export":return backup();
            case "backup.restore":{JSONObject restored=restore(in);cleanup();return restored;}
            default:throw new Failure("INPUT","未知操作");
        }
    }
    static JSONObject find(JSONObject db,String sourceId) throws Exception {validId(sourceId);JSONArray a=db.getJSONArray("sources");for(int i=0;i<a.length();i++)if(a.getJSONObject(i).getString("id").equals(sourceId))return a.getJSONObject(i);throw new Failure("NOT_FOUND","订阅不存在");}
    static URL validUrl(String s) throws Exception {if(s.length()>8192)throw new Failure("INPUT","地址过长");URL u;try{u=new URL(s);}catch(Exception e){throw new Failure("INPUT","请输入有效订阅地址");}if(!Arrays.asList("http","https").contains(u.getProtocol())||u.getHost().isEmpty()||s.matches(".*[\\r\\n\\x00].*"))throw new Failure("INPUT","仅支持 HTTP(S) 地址");return u;}
    // Selection defines which future downloads may produce a configuration;
    // changing it never switches the currently running core.
    static void select(JSONObject profile,String core,String id) throws Exception {
        JSONObject active=profile.getJSONObject("active_full");
        if(active.optString(core).equals(id))return;
        if(id.isEmpty())active.remove(core);else active.put(core,id);
        JSONObject pending=profile.getJSONObject("pending");
        JSONObject entry=pending.optJSONObject(core);
        if(entry!=null&&!"local".equals(entry.optString("source")))pending.remove(core);
    }

    static JSONObject selectSource(JSONObject in) throws Exception {
        try(Guard config=new Guard("configuration",true);Guard g=new Guard("metadata",true)){
            guardIdle();
            JSONObject profile=json(PROFILES);
            JSONObject db=json(SUBS);
            String id=in.optString("id");
            String c;
            if(id.isEmpty())c=core(in.optString("core","clash"));
            else {
                JSONObject source=find(db,id);
                if(!source.getString("kind").equals("full")||!source.optBoolean("enabled"))
                    throw new Failure("INPUT","只能选择已启用的完整配置来源");
                c=source.getString("core");
                if(!cacheState(source).equals("cached"))
                    throw new Failure("CONFIG","这个订阅还没有可用的缓存。先更新这个订阅，再准备切换。");
                identifySubscription(loadYaml(read(cache(source.getString("cache")))),c,"full");
            }
            JSONObject pending=profile.getJSONObject("pending"),previous=pending.optJSONObject(c);
            if(previous!=null&&"local".equals(previous.optString("source")))
                throw new Failure("BUSY","已有手工配置待应用。请先处理这份配置，再切换订阅。");
            if(!c.equals("clash")&&id.isEmpty()){
                select(profile,c,id);
                save(PROFILES,profile);
                return profile;
            }
            JSONObject selected=new JSONObject();
            if(!id.isEmpty())selected.put(c,id);
            File candidate=generate(c,db,selected);
            if(candidate==null)
                throw new Failure("CONFIG","没有已缓存的可用节点，请先更新节点订阅。");
            File published=null;
            try{
                checkSource(candidate,c);
                String owner=id.isEmpty()?"nodes":id;
                published=publishCandidate(c,candidate);
                select(profile,c,id);
                pending.put(c,new JSONObject().put("path",published.getCanonicalPath()).put("source",owner)
                    .put("created",System.currentTimeMillis())
                    .put("members",subscriptionMembers(c,owner,db.getJSONArray("sources"))));
                save(PROFILES,profile);
            }catch(Exception failure){
                candidate.delete();
                if(published!=null)published.delete();
                throw failure;
            }
            return profile;
        }
    }

    static void invalidateSource(JSONObject profile,JSONObject source) throws Exception {
        String c=source.getString("core"),sid=source.getString("id");
        JSONObject pending=profile.getJSONObject("pending"),entry=pending.optJSONObject(c);
        if(entry==null)return;
        String owner=entry.optString("source");
        if(sid.equals(owner)||("nodes".equals(owner)&&"nodes".equals(source.optString("kind"))
                &&(!entry.has("members")||entry.getJSONObject("members").has(sid))))pending.remove(c);
    }

    static boolean hasEnabledSource(JSONArray sources,String core) throws Exception {
        for(int i=0;i<sources.length();i++){
            JSONObject item=sources.getJSONObject(i);
            if(core.equals(item.optString("core"))&&item.optBoolean("enabled"))return true;
        }
        return false;
    }

    static JSONObject saveSource(JSONObject in) throws Exception {
        String name=in.optString("name","").trim(),url=in.optString("url","").trim(),c=core(in.optString("core","clash")),kind=in.optString("kind","nodes");validUrl(url);
        if(name.isEmpty()||name.length()>80)throw new Failure("INPUT","名称需为 1–80 个字符");if(!c.equals("clash")&&!c.equals("sing-box"))throw new Failure("UNSUPPORTED","该内核暂不支持订阅，请导入配置");if(!Arrays.asList("nodes","full").contains(kind)||c.equals("sing-box")&&!kind.equals("full"))throw new Failure("INPUT","sing-box 仅支持完整配置");
        try(Guard config=new Guard("configuration",true);Guard g=new Guard("metadata",true)){
            guardIdle();
            JSONObject db=json(SUBS),p=json(PROFILES);
            JSONArray sources=db.getJSONArray("sources");
            boolean enabled=in.optBoolean("enabled",true);
            JSONObject source;
            if(in.has("id")){
                source=find(db,in.getString("id"));
                String oldCore=source.getString("core");
                boolean changed=!oldCore.equals(c)||!kind.equals(source.optString("kind"))||!url.equals(source.optString("url"));
                if(changed||!enabled)invalidateSource(p,source);
                if(changed){
                    for(String k:Arrays.asList("cache","message","summary","update_failed","last_success","last_attempt"))source.remove(k);
                    source.put("state","new");
                }
                if((!oldCore.equals(c)||!kind.equals("full")||!enabled)
                        &&p.getJSONObject("active_full").optString(oldCore).equals(source.getString("id")))
                    select(p,oldCore,"");
            }else{
                if(sources.length()>=64)throw new Failure("LIMIT","最多支持 64 个订阅源");
                source=new JSONObject().put("id",id()).put("state","new");
                // Choose a default only for the first source. Adding another
                // feed cannot switch away from an existing node collection.
                if(enabled&&kind.equals("full")&&!hasEnabledSource(sources,c)&&!p.getJSONObject("active_full").has(c))
                    select(p,c,source.getString("id"));
                sources.put(source);
            }
            boolean autoName=name.equals(source.optString("name"))&&SubscriptionName.automatic(source);
            source.put("auto_name",autoName).put("name",name).put("url",url).put("core",c).put("kind",kind).put("enabled",enabled).put("auto",in.optBoolean("auto",true));
            db.put("revision",db.optLong("revision")+1);
            save(SUBS,db);
            save(PROFILES,p);
            return source;
        }
    }

    static JSONObject deleteSource(String sourceId) throws Exception {
        try(Guard config=new Guard("configuration",true);Guard g=new Guard("metadata",true)){
            guardIdle();
            JSONObject db=json(SUBS),p=json(PROFILES),source=find(db,sourceId);
            invalidateSource(p,source);
            String c=source.getString("core");
            if(p.getJSONObject("active_full").optString(c).equals(sourceId))select(p,c,"");
            JSONArray old=db.getJSONArray("sources"),next=new JSONArray();
            for(int i=0;i<old.length();i++)if(!old.getJSONObject(i).getString("id").equals(sourceId))next.put(old.get(i));
            db.put("sources",next).put("revision",db.optLong("revision")+1);
            save(SUBS,db);
            save(PROFILES,p);
            return new JSONObject().put("deleted",true).put("message","已删除订阅；运行配置保持不变，请重新更新并应用");
        }
    }
    static JSONObject saveConfig(JSONObject in) throws Exception {
        try(Guard g=new Guard("configuration",true)){
            guardIdle();
            JSONObject old=config();String current=old.getString("bin_name");StringBuilder content=new StringBuilder(read(file("settings.ini")));boolean dirty=false;
            for(Iterator<String> it=in.keys();it.hasNext();){String k=it.next();String value;if(BOOLS.contains(k)){if(!(in.get(k) instanceof Boolean))throw new Failure("INPUT","开关值不合法");value=in.getBoolean(k)?"true":"false";}
                else if(STRINGS.contains(k)){value=in.getString(k);validateSetting(k,value,in.optString("bin_name",current));value=shellQuote(value);}else if(k.equals("wifi_ssids_list")){JSONArray a=in.getJSONArray(k);if(a.length()>64)throw new Failure("INPUT","SSID 列表过长");StringBuilder array=new StringBuilder("(");for(int i=0;i<a.length();i++){String s=a.getString(i);if(s.length()>64||s.contains("\n"))throw new Failure("INPUT","SSID 不合法");array.append(shellQuote(s)).append(' ');}value=array.append(')').toString();}else throw new Failure("INPUT","未知设置字段");
                Pattern pattern=Pattern.compile("^\\s*"+Pattern.quote(k)+"\\s*=.*$");String line=k+"="+value;boolean written=false;StringBuilder replaced=new StringBuilder();for(String previous:content.toString().split("\n",-1)){if(pattern.matcher(previous).matches()){if(!written)replaced.append(line).append('\n');written=true;}else replaced.append(previous).append('\n');}if(!written)replaced.append(line).append('\n');content=replaced;
                if(!Arrays.asList("auto_start","manager_service_control","inotify_log_enabled").contains(k)&&!String.valueOf(old.opt(k)).equals(String.valueOf(in.opt(k))))dirty=true;
            }
            if(in.has("bin_name")&&!in.getString("bin_name").equals(current)&&running())throw new Failure("RUNNING","请先停止服务再切换内核");
            File test=file("run/settings-check.ini");atomic(test,content.toString(),0600);try{require(exec(10,SHELL,"-n",test.getPath()),"设置语法错误");atomic(file("settings.ini"),content.toString(),0644);}finally{test.delete();}
            if(dirty){try(Guard meta=new Guard("metadata",true)){JSONObject p=json(PROFILES);p.put("network_pending",true);save(PROFILES,p);}}
            return config();}
    }
    static void validateSetting(String k,String v,String c) throws Exception {
        if(v.length()>80||v.contains("\n"))throw new Failure("INPUT","设置值不合法");
        if(k.equals("bin_name"))core(v);
        if(k.equals("network_mode")){if(!Arrays.asList("redirect","tproxy","mixed","enhance","tun").contains(v))throw new Failure("INPUT","代理模式不合法");if((c.equals("xray")||c.equals("v2fly"))&&!v.equals("tproxy")||c.equals("hysteria")&&!Arrays.asList("redirect","tproxy","enhance").contains(v))throw new Failure("UNSUPPORTED","当前内核不支持该模式");}
        if(k.equals("xclash_option")&&!Arrays.asList("mihomo","premium").contains(v))throw new Failure("INPUT","Clash 内核选择不合法");
        if(k.equals("use_wifi_list_mode")&&!Arrays.asList("blacklist","whitelist").contains(v))throw new Failure("INPUT","SSID 策略不合法");
        if(k.endsWith("_port")){try{int p=Integer.parseInt(v);if(p<1||p>65535)throw new Exception();}catch(Exception e){throw new Failure("INPUT","端口需为 1–65535");}}
        if(k.equals("memcg_limit")&&!v.matches("[1-9][0-9]*[MGK]?"))throw new Failure("INPUT","内存上限格式不合法");
        if(k.equals("allow_cpu")&&!v.matches("[0-9]+(-[0-9]+)?(,[0-9]+(-[0-9]+)?)*"))throw new Failure("INPUT","CPU 列表格式不合法");
        if(k.equals("weight")&&!v.isEmpty()&&(!v.matches("[0-9]+")||Integer.parseInt(v)<10||Integer.parseInt(v)>1000))throw new Failure("INPUT","I/O 权重需为 10–1000");
    }
    static JSONObject saveFilter(JSONObject in) throws Exception {try(Guard g=new Guard("configuration",true)){
        guardIdle();
        String key=in.getString("kind"),text=in.getString("text");String name=key.equals("packages")?"package.list.cfg":key.equals("interfaces")?"ap.list.cfg":key.equals("gids")?"gid.list.cfg":"";if(name.isEmpty()||text.length()>262144)throw new Failure("INPUT","过滤配置不合法");for(String line:text.split("\n")){line=line.trim();if(line.isEmpty()||line.startsWith("#"))continue;String regex=key.equals("packages")?"(mode:(blacklist|whitelist)|([0-9]+:)?[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+)":key.equals("interfaces")?"(allow|ignore) [a-zA-Z0-9_+.-]+":"[0-9]{1,10}";if(!line.matches(regex))throw new Failure("INPUT","过滤列表有一行格式不正确，请检查注释和每行的值。");}if(key.equals("packages")&&!text.matches("(?s).*mode:(blacklist|whitelist).*"))throw new Failure("INPUT","请选择应用过滤模式");atomic(file(name),text+"\n",0644);try(Guard meta=new Guard("metadata",true)){JSONObject p=json(PROFILES);p.put("network_pending",true);save(PROFILES,p);}return new JSONObject().put("saved",true);}}
    static JSONObject stageContent(JSONObject in) throws Exception {
        String c=core(in.optString("core",setting("bin_name","clash"))),content=in.getString("content");
        if(content.length()>4*1024*1024)throw new Failure("LIMIT","配置过大");
        File candidate=newCandidate();
        try{
            atomic(candidate,content,0644);
            stage(c,candidate,"local",null,null);
        }finally{candidate.delete();}
        cleanup();
        return new JSONObject().put("pending",true).put("message","配置验证通过，已保存为待应用版本");
    }
    static JSONObject saveProfile(JSONObject in) throws Exception {
        String c=core(in.optString("core",setting("bin_name","clash"))),name=in.optString("name","").trim();
        if(name.isEmpty()||name.length()>80)throw new Failure("INPUT","请填写配置档案名称");
        // Keep provider files available from validation through publication.
        try(Guard config=new Guard("configuration",true)){
            File candidate=newCandidate();
            try{
                atomic(candidate,in.getString("content"),0644);
                checkSource(candidate,c);
                String profileId=id();
                JSONObject p=new JSONObject().put("id",profileId).put("core",c).put("name",name)
                    .put("content",read(candidate)).put("created",System.currentTimeMillis());
                save(file("profiles/saved/"+profileId+".json"),p);
                return new JSONObject().put("id",profileId);
            }finally{candidate.delete();}
        }
    }
    static void validate(File f,String c) throws Exception {
        if(!binary(c).canExecute())throw new Failure("DEPENDENCY","请先安装所选内核，再验证和更新配置");Result r;
        if(c.equals("clash"))r=exec(60,binary(c).getPath(),"-t","-d",file(c).getPath(),"-f",f.getPath());
        else if(c.equals("sing-box"))r=exec(60,binary(c).getPath(),"check","-D",file(c).getPath(),"-c",f.getPath());
        else if(c.equals("xray"))r=exec(60,binary(c).getPath(),"run","-test","-config",f.getPath());
        else if(c.equals("v2fly"))r=exec(60,binary(c).getPath(),"test","-c",f.getPath());
        else throw new Failure("UNSUPPORTED","Hysteria 尚无可靠的离线校验入口，请使用已验证的配置");require(r,"配置验证失败");
    }
    @SuppressWarnings("unchecked")
    static Map<String,Object> section(Map<String,Object> data,String key) throws Failure {
        Object value=data.get(key);
        if(value!=null&&!(value instanceof Map))throw new Failure("FORMAT",key+" 必须是一个映射");
        // Make a copy: an aliased TUN/DNS mapping may also occur elsewhere.
        Map<String,Object> result=value==null?new LinkedHashMap<>():new LinkedHashMap<>((Map<String,Object>)value);
        data.put(key,result);
        return result;
    }
    static void filterTun(Map<String,Object> tun,String filter,File packages) throws Exception {
        String mode="blacklist";
        List<String> entries=new ArrayList<>();
        for(String line:filter.split("\n")){
            String item=line.split("#",2)[0].trim();
            if(item.startsWith("mode:"))mode=item.substring(5).trim();
            else if(!item.isEmpty())entries.add(item);
        }
        boolean white=mode.equals("whitelist")||mode.equals("white");
        if(!white&&!mode.equals("blacklist")&&!mode.equals("black"))throw new Failure("CONFIG","未知的应用过滤模式");
        if(entries.isEmpty()){
            if(white)throw new Failure("CONFIG","应用白名单为空，请选择至少一个应用");
            return;
        }
        Map<String,Integer> appIds=new HashMap<>();
        try(BufferedReader lines=new BufferedReader(new InputStreamReader(new FileInputStream(packages),StandardCharsets.UTF_8))){
            String line;
            while((line=lines.readLine())!=null){
                String[] fields=line.split("\\s+",3);
                if(fields.length>=2)appIds.put(fields[0],Integer.parseInt(fields[1]));
            }
        }
        Set<Integer> uids=new LinkedHashSet<>();
        for(String item:entries){
            int split=item.indexOf(':');
            String name=item.substring(split+1);
            int user=split<0?0:Integer.parseInt(item.substring(0,split));
            Integer app=appIds.get(name);
            if(app==null)throw new Failure("CONFIG","无法匹配应用："+item+"，请检查应用过滤列表");
            long uid=user*100000L+app;
            if(app<0||app>=100000||user<0||uid>Integer.MAX_VALUE)throw new Failure("CONFIG","无效的应用 UID："+item);
            uids.add((int)uid);
        }
        // Android's package expansion includes every user. Explicit UIDs
        // distinguish 0:app and 10:app and shared UIDs are naturally deduplicated.
        for(String key:Arrays.asList("include-package","exclude-package","include-uid","exclude-uid",
                "include-uid-range","exclude-uid-range"))tun.remove(key);
        tun.put(white?"include-uid":"exclude-uid",new ArrayList<>(uids));
    }
    static String renderMihomo(String source,File packages) throws Exception {
        Map<String,Object> data=loadYaml(source);
        if(data.isEmpty())throw new Failure("EMPTY_CONFIG","Mihomo 配置只有注释或内容为空");
        String mode=setting("network_mode","tproxy");
        boolean enabled=mode.equals("tun")||mode.equals("mixed");
        data.put("tproxy-port",Integer.parseInt(setting("tproxy_port","9898")));
        data.put("redir-port",Integer.parseInt(setting("redir_port","9797")));
        data.putIfAbsent("external-controller","127.0.0.1:9090");
        data.putIfAbsent("external-ui","./dashboard");
        data.put("ipv6",setting("ipv6","false").equals("true"));
        Map<String,Object> tun=section(data,"tun");
        tun.put("enable",enabled);
        if(enabled){
            tun.put("auto-route",true);
            tun.putIfAbsent("auto-detect-interface",true);
            tun.putIfAbsent("auto-redirect",true);
            tun.putIfAbsent("stack","mixed");
            tun.putIfAbsent("device","meta");
            tun.putIfAbsent("iproute2-table-index",2022);
            tun.putIfAbsent("dns-hijack",Arrays.asList("any:53","tcp://any:53"));
            filterTun(tun,read(file("package.list.cfg")),packages);
        }
        String filters=read(file("package.list.cfg"));
        boolean filtered=Pattern.compile("(?m)^\\s*(?:\\d+:)?[\\w]+\\.").matcher(filters).find()
            ||Pattern.compile("(?m)^ignore ").matcher(read(file("ap.list.cfg"))).find()
            ||Pattern.compile("(?m)^\\d+\\s*$").matcher(read(file("gid.list.cfg"))).find();
        boolean defaultDns=data.get("dns")==null;
        Map<String,Object> dns=section(data,"dns");
        if(defaultDns){
            dns.put("enable",true);
            dns.put("nameserver",Arrays.asList("223.5.5.5","119.29.29.29"));
        }
        if(!mode.equals("tun")){
            dns.putIfAbsent("listen","0.0.0.0:1053");
            dns.putIfAbsent("enhanced-mode","fake-ip");
            if(filtered&&"fake-ip".equals(dns.get("enhanced-mode"))){
                dns.put("enhanced-mode","redir-host");
                if(data.get("sniffer")!=null)section(data,"sniffer").put("enable",true);
            }
        }
        return dumpYaml(data);
    }
    // Only subscription imports inherit device-local settings. A local editor
    // or saved profile must be able to intentionally change those settings.
    static String subscriptionSource(String source) throws Exception {
        Map<String,Object> downloaded=loadYaml(source),local=loadYaml(read(active("clash")));
        downloaded.put("external-controller",local.getOrDefault("external-controller","127.0.0.1:9090"));
        downloaded.put("secret",local.getOrDefault("secret",""));
        downloaded.put("external-ui",local.getOrDefault("external-ui","./dashboard"));
        if(local.get("tun")!=null){
            Map<String,Object> tun=section(downloaded,"tun"),prior=section(local,"tun");
            for(String key:Arrays.asList("device","stack","dns-hijack","auto-redirect","auto-detect-interface","iproute2-table-index",
                    "include-android-user","include-package","exclude-package","include-uid","exclude-uid","include-uid-range","exclude-uid-range"))
                if(prior.containsKey(key))tun.put(key,prior.get(key));
        }
        if(local.get("dns")!=null&&downloaded.get("dns")!=null){
            Map<String,Object> dns=section(downloaded,"dns"),prior=section(local,"dns");
            for(String key:Arrays.asList("listen","enhanced-mode"))
                if(prior.containsKey(key))dns.put(key,prior.get(key));
        }
        return dumpYaml(downloaded);
    }
    static String checkSource(File source,String c) throws Exception {
        if(!source.isFile())throw new Failure("CONFIG","找不到待校验的配置文件");
        if(!mihomo(c)){validate(source,c);return null;}
        String runtime=renderMihomo(read(source),new File("/data/system/packages.list"));
        File check=File.createTempFile("check-",".yaml",file("run"));
        try{
            try(FileOutputStream out=new FileOutputStream(check)){
                out.write(runtime.getBytes(StandardCharsets.UTF_8));
            }
            validate(check,c);
        }
        finally{check.delete();}
        return runtime;
    }
    static File candidateFile(JSONObject entry) throws Exception {
        File candidate=new File(entry.getString("path"));
        if(!candidate.getCanonicalPath().startsWith(file("run/pending").getCanonicalPath()+File.separator))
            throw new Failure("CONFIG","待应用路径不合法");
        return candidate;
    }
    // Validation and launch must inspect the same version. A downloaded
    // subscription is not the active file until forwarding has succeeded.
    static File startupInput(String core,JSONObject entry) throws Exception {
        if(entry==null)return active(core);
        File input=candidateFile(entry);
        if(!input.isFile())
            throw new Failure("CONFIG","待应用文件丢失，请重新更新订阅或保存配置");
        return input;
    }
    static String validateStartup(String core,File input) throws Exception {
        try{
            return checkSource(input,core);
        }catch(Failure error){
            if(!error.code.equals("EMPTY_CONFIG")||!input.equals(active(core)))throw error;
            if(hasEnabledSource(json(SUBS).getJSONArray("sources"),core))
                throw new Failure("CONFIG","订阅已保存，尚无可启动的配置。请到「订阅」确认当前来源并更新，或在「任务」查看更新结果。");
            throw new Failure("CONFIG","请导入 Mihomo 配置，或在「订阅」中启用并更新订阅。");
        }
    }
    static void guardIdle() throws Failure {
        if(PREPARING.exists())throw new Failure("BUSY","服务正在启动，请稍后再试");
    }
    // One pending file per core. "pending" on a subscription was only a
    // download flag in 1.10.3; the file and its provenance are authoritative.
    static JSONObject pendingEntry(String c,JSONObject profile,JSONObject db) throws Exception {
        JSONObject entry=profile.getJSONObject("pending").optJSONObject(c);
        if(entry==null||"local".equals(entry.optString("source")))return entry;
        String owner=entry.getString("source");
        if(!owner.equals(profile.getJSONObject("active_full").optString(c,"nodes")))return null;
        File candidate=candidateFile(entry);
        if(!candidate.isFile())return null;
        JSONObject members=entry.optJSONObject("members");
        if(members==null){
            // Older node snapshots carry their exact member IDs in the provider names.
            members=new JSONObject();
            if("nodes".equals(owner)){
                Object providers=loadYaml(read(candidate)).get("proxy-providers");
                if(providers instanceof Map)for(Object key:((Map<?,?>)providers).keySet()){
                    String name=String.valueOf(key);
                    if(name.matches("box_b_[a-f0-9]{32}"))members.put(name.substring(4),"");
                }
            }else members.put(owner,"");
            entry.put("members",members);
        }
        int found=0;
        JSONArray sources=db.getJSONArray("sources");
        for(int i=0;i<sources.length();i++){
            JSONObject source=sources.getJSONObject(i);
            if(members.has(source.getString("id"))&&participates(c,owner,source))found++;
        }
        return found>0&&found==members.length()?entry:null;
    }

    static boolean participates(String c,String owner,JSONObject source){
        if(!source.optBoolean("enabled")||!c.equals(source.optString("core")))return false;
        if(owner.equals("nodes"))return "nodes".equals(source.optString("kind"));
        return "full".equals(source.optString("kind"))&&owner.equals(source.optString("id"));
    }

    static String cacheState(JSONObject source) throws Exception {
        if(source.has("cache")){
            try{cache(source.getString("cache"));return "cached";}
            catch(Failure missing){if(!missing.code.equals("CONFIG"))throw missing;}
        }
        return "new";
    }

    static JSONObject subscriptions(JSONObject db,JSONObject profile) throws Exception {
        JSONObject pending=profile.optJSONObject("pending");
        if(pending!=null)for(String c:CORES){
            if(pending.has(c)&&pendingEntry(c,profile,db)==null)pending.remove(c);
        }
        JSONArray sources=db.optJSONArray("sources");
        for(int i=0;sources!=null&&i<sources.length();i++){
            JSONObject s=sources.getJSONObject(i);
            JSONObject entry=pending==null?null:pending.optJSONObject(s.getString("core"));
            String state=s.optString("state");
            s.put("cache_available",cacheState(s).equals("cached"));
            s.put("update_failed",s.optBoolean("update_failed")||"failed".equals(state));
            if(entry!=null&&entry.has("members")&&entry.getJSONObject("members").has(s.getString("id")))
                s.put("state","pending");
            else if("pending".equals(state)||"cached".equals(state)||"new".equals(state))
                s.put("state",cacheState(s));
        }
        return db.put("profiles",profile);
    }

    static File newCandidate() {
        return file("run/config-"+id()+".tmp");
    }
    static File publishCandidate(String core,File prepared) throws IOException {
        File target=file("run/pending/"+core+"-"+id()+".json");
        target.getParentFile().mkdirs();
        if(!prepared.renameTo(target))throw new IOException("无法暂存已验证的配置");
        return target;
    }

    static File stage(String c,File candidate,String source,String expected,JSONObject snapshot) throws Exception {
        try(Guard guard=new Guard("configuration",true);Guard g=new Guard("metadata",true)){
            guardIdle();
            if(expected!=null&&!digest(read(PROFILES)).equals(expected))
                throw new Failure("CHANGED","配置档案已改变，请重新更新；用户保存的档案保持不变");
            JSONObject p=json(PROFILES),pending=p.getJSONObject("pending");
            JSONObject entry=new JSONObject().put("source",source).put("created",System.currentTimeMillis());
            if(snapshot!=null){
                JSONObject current=json(SUBS);
                if(snapshot.optLong("revision")!=current.optLong("revision"))
                    throw new Failure("CHANGED","订阅已改变，请重新更新生成配置");
                entry.put("members",subscriptionMembers(c,source,snapshot.getJSONArray("sources")));
                JSONObject effective=pendingEntry(c,p,current);
                File comparable=effective==null?active(c):candidateFile(effective);
                if(sameFileContents(candidate,comparable))return null;
            }
            checkSource(candidate,c);
            File published=publishCandidate(c,candidate);
            try{
                pending.put(c,entry.put("path",published.getCanonicalPath()));
                save(PROFILES,p);
            }catch(Exception failure){published.delete();throw failure;}
            return published;
        }
    }
    static JSONObject subscriptionMembers(String core,String owner,JSONArray sources) throws Exception {
        JSONObject members=new JSONObject();
        for(int i=0;i<sources.length();i++){
            JSONObject source=sources.getJSONObject(i);
            if(participates(core,owner,source)&&source.has("cache"))
                members.put(source.getString("id"),source.getString("cache"));
        }
        return members;
    }
    static void markCommitted(String c,JSONObject entry,boolean started,JSONArray sources) throws Exception {
        JSONObject members=entry==null?null:entry.optJSONObject("members");
        for(int i=0;i<sources.length();i++){
            JSONObject item=sources.getJSONObject(i);
            if(!item.optString("core").equals(c))continue;
            String state=item.optString("state");
            if(entry==null){
                if(started&&state.equals("prepared"))item.put("state","applied");
                else if(state.equals("pending"))item.put("state",cacheState(item));
                continue;
            }
            String sid=item.getString("id");
            boolean selected=members!=null&&members.has(sid)&&
                (members.optString(sid).isEmpty()||members.optString(sid).equals(item.optString("cache")));
            if(selected){
                if("failed".equals(state))item.put("update_failed",true);
                item.put("state",started?"applied":"prepared");
            }
            else if(Arrays.asList("applied","prepared","pending").contains(state))item.put("state",cacheState(item));
        }
    }
    static void committed(String c,JSONObject entry,boolean started) throws Exception {
        try(Guard meta=new Guard("metadata",true)){
            JSONObject profile=json(PROFILES),pending=profile.getJSONObject("pending");
            if(entry!=null){
                if(!pending.has(c)||!entry.getString("path").equals(pending.getJSONObject(c).getString("path")))
                    throw new Failure("CHANGED","待应用配置已改变，请重新应用");
                pending.remove(c);
            }
            if(started)profile.put("network_pending",false);
            String original=read(SUBS);
            JSONObject db=new JSONObject(original);
            markCommitted(c,entry,started,db.getJSONArray("sources"));
            save(SUBS,db);
            try{save(PROFILES,profile);}
            catch(Exception failure){
                try{atomic(SUBS,original,0600);}
                catch(Exception rollback){failure.addSuppressed(rollback);}
                throw failure;
            }
            if(entry!=null)candidateFile(entry).delete();
        }
    }
    static void restoreFile(File file,String previous) throws Exception {
        if(previous==null){
            if(file.exists()&&!file.delete())throw new IOException("无法移除失败的配置");
        }else atomic(file,previous,0600);
    }

    static JSONObject deleteCurrentConfig() throws Exception {
        boolean deleted;
        try(Guard guard=new Guard("configuration",true);Guard metadata=new Guard("metadata",true)){
            guardIdle();
            Result serviceState=script("box.tool","service-state");
            require(serviceState,"无法确认代理状态");
            if(!serviceState.text.equals("stopped"))
                throw new Failure("RUNNING","请先停止代理，再删除当前配置。");
            String c=setting("bin_name","clash");
            JSONObject db=json(SUBS);
            JSONArray sources=db.getJSONArray("sources");
            File sourceFile=active(c);
            if(Files.isDirectory(sourceFile.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new Failure("CONFIG","该配置路径是目录，未删除。");
            deleted=Files.deleteIfExists(sourceFile.toPath());
            if(c.equals("clash"))Files.deleteIfExists(RUNTIME.toPath());
            Files.deleteIfExists(BoxActivation.currentRecord(c).toPath());
            // Only the applied/prepared label belongs to the removed source.
            // Keep subscriptions, their caches, and any queued candidate intact.
            boolean changed=false;
            for(int i=0;i<sources.length();i++){
                JSONObject source=sources.getJSONObject(i);
                if(c.equals(source.optString("core"))&&Arrays.asList("applied","prepared").contains(source.optString("state"))){
                    source.put("state",cacheState(source));
                    changed=true;
                }
            }
            if(changed)save(SUBS,db);
        }
        cleanup();
        return new JSONObject().put("deleted",deleted)
            .put("message",deleted?"已删除当前配置，订阅、配置档案和待应用配置仍保留。":"没有已保存的当前配置。");
    }

    static JSONObject discardPendingConfig() throws Exception {
        boolean discarded=false;
        try(Guard guard=new Guard("configuration",true);Guard metadata=new Guard("metadata",true)){
            guardIdle();
            String c=setting("bin_name","clash");
            JSONObject profile=json(PROFILES),pending=profile.getJSONObject("pending");
            JSONObject entry=pending.optJSONObject(c);
            if(entry!=null){
                File candidate=candidateFile(entry);
                pending.remove(c);
                save(PROFILES,profile);
                candidate.delete();
                discarded=true;
            }
        }
        if(discarded)cleanup();
        return new JSONObject().put("discarded",discarded)
            .put("message",discarded?"已丢弃待应用配置，当前配置未更改。":"没有待应用的配置。");
    }
    // Startup spans separate app_process invocations. Delay committing the
    // editable source until the service and forwarding rules have both passed.
    static void finishStart(boolean started) throws Exception {
        if(!PREPARING.isFile())return;
        JSONObject start=json(PREPARING),entry=start.optJSONObject("entry");
        String c=start.getString("core");
        File source=active(c),output=start.getBoolean("runtime")?RUNTIME:source;
        if(started){
            boolean replaceSource=entry!=null&&output==RUNTIME;
            String previousSource=replaceSource&&source.isFile()?read(source):null;
            try{
                if(replaceSource)atomic(source,read(candidateFile(entry)),0644);
                committed(c,entry,true);
            }catch(Exception failure){
                if(replaceSource)
                    try{restoreFile(source,previousSource);}
                    catch(Exception rollback){failure.addSuppressed(rollback);}
                throw failure;
            }
            BoxActivation.recordApplied(c,entry);
        }else if(start.getBoolean("changed")){
            restoreFile(output,start.getBoolean("previous")?read(PREVIOUS):null);
        }
        if(!PREPARING.delete())throw new IOException("无法结束启动事务");
        Files.deleteIfExists(PREVIOUS.toPath());
    }
    static void applyPending(boolean reload) throws Exception {
        applyPending(reload,null,true);
    }
    static boolean applyPending(boolean reload,String expectedPath,boolean includePending) throws Exception {
        boolean live;
        try(Guard guard=new Guard("configuration",true)){
            if(PREPARING.exists()){
                if(reload)throw new Failure("BUSY","服务正在启动，请稍后重试");
                finishStart(false);
            }
            String c=setting("bin_name","clash");
            JSONObject profile=json(PROFILES);
            JSONObject entry=includePending?pendingEntry(c,profile,json(SUBS)):null;
            if(expectedPath!=null&&(entry==null||!entry.getString("path").equals(expectedPath)))
                throw new Failure("CHANGED","待应用档案已改变，请重新更新；当前配置保持不变");
            live=reload&&running();
            if(live&&profile.optBoolean("network_pending"))
                throw new Failure("RESTART_REQUIRED","网络配置已改变，请使用手动重启应用");
            boolean managed=mihomo(c);
            File source=active(c),output=managed?RUNTIME:source;
            File input=startupInput(c,entry);
            boolean write=managed||entry!=null;
            String runtime=write?validateStartup(c,input):null;
            String before=output.exists()?read(output):null;
            if(!reload){
                JSONObject start=new JSONObject().put("core",c).put("entry",entry).put("runtime",managed)
                    .put("changed",write).put("previous",before!=null);
                if(write&&before!=null)atomic(PREVIOUS,before,0600);
                save(PREPARING,start);
                try{if(write)atomic(output,managed?runtime:read(input),managed?0600:0644);}
                catch(Exception e){finishStart(false);throw e;}
                return false;
            }
            if(live&&!c.equals("clash"))throw new Failure("RESTART_REQUIRED","该内核需要手动重启应用配置");
            if(live&&managed){
                if(before==null)throw new Failure("RESTART_REQUIRED","请先手动重启以生成运行配置");
                Map<String,Object> old=loadYaml(before),next=loadYaml(runtime);
                for(String key:Arrays.asList("external-controller","secret"))
                    if(!Objects.equals(old.get(key),next.get(key)))throw new Failure("RESTART_REQUIRED","控制面板设置已改变，请手动重启");
                for(String key:Arrays.asList("device","iproute2-table-index","enable"))
                    if(!Objects.equals(section(old,"tun").get(key),section(next,"tun").get(key)))
                        throw new Failure("RESTART_REQUIRED","TUN 接口或路由设置已改变，请手动重启");
            }
            String previousSource=entry!=null&&source.exists()?read(source):null;
            if(write)atomic(output,managed?runtime:read(input),managed?0600:0644);
            try{
                if(live)reloadAndRenew(output);
                if(managed&&entry!=null)atomic(source,read(input),0644);
                committed(c,entry,live);
                if(live)BoxActivation.recordApplied(c,entry);
            }catch(Exception error){
                restoreFile(output,before);
                if(managed&&entry!=null)restoreFile(source,previousSource);
                if(live){
                    try{reloadAndRenew(output);}
                    catch(Exception rollback){throw new Failure("ROLLBACK","应用失败，旧文件已恢复，但内核或转发规则恢复失败，请手动重启服务");}
                }
                throw error;
            }
        }
        cleanup();
        return live;
    }
    static void reloadAndRenew(File target) throws Exception {
        reloadRuntime(target);
        require(script("box.iptables","renew","reload"),"转发规则刷新失败");
    }
    static void reloadRuntime(File target) throws Exception {
        Map<String,Object> config=loadYaml(read(target));
        String controller=String.valueOf(config.getOrDefault("external-controller","127.0.0.1:9090"));
        int port;
        try{port=Integer.parseInt(controller.substring(controller.lastIndexOf(':')+1));}
        catch(Exception e){throw new Failure("CONFIG","控制端口无效");}
        HttpURLConnection conn=(HttpURLConnection)new URL("http://127.0.0.1:"+port+"/configs?force=true").openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(30000);
        conn.setRequestMethod("PUT");
        conn.setRequestProperty("Content-Type","application/json");
        String secret=String.valueOf(config.getOrDefault("secret",""));
        if(!secret.isEmpty())conn.setRequestProperty("Authorization","Bearer "+secret);
        conn.setDoOutput(true);
        try{
            try(OutputStream out=conn.getOutputStream()){
                out.write(new JSONObject().put("path",target.getCanonicalPath()).toString().getBytes(StandardCharsets.UTF_8));
            }
            int status=conn.getResponseCode();
            if(status<200||status>=300)throw new Failure("RELOAD","内核重载失败，HTTP "+status);
        }finally{conn.disconnect();}
        if(!running())throw new Failure("RELOAD","重载后内核未运行，不能确认应用成功");
    }
    static JSONObject service(String action) throws Exception {
        switch(action){
            case "start":
                if(running()){
                    Result current=script("box.iptables","check");
                    if(current.code==0||checkBusy(current))
                        return healthFields(true,current).put("action",action)
                            .put("message",current.code==0?"服务已在运行":"服务已在运行，转发检查繁忙，未重启代理。");
                }
                require(script("box.service","start"),"代理未能启动，请先验证配置");
                require(script("box.iptables","enable"),"转发规则加载失败");
                if(!running())throw new Failure("SERVICE","内核进程未运行");
                break;
            case "stop":Result rules=script("box.iptables","disable"),stopped=script("box.service","stop");require(stopped,"停止失败");cleanup();require(rules,"转发规则清理失败");break;
            case "reload":applyPending(true);break;
            case "restart":require(script("box.service","restart"),"重启失败");break;
            case "check":{
                try(Guard guard=new Guard("configuration",true)){
                    String selected=setting("bin_name","clash");
                    JSONObject entry=pendingEntry(selected,json(PROFILES),json(SUBS));
                    validateStartup(selected,startupInput(selected,entry));
                    return new JSONObject().put("running",running()).put("action",action)
                        .put("pending",entry!=null).put("message",entry==null?"当前配置验证通过":"待应用配置验证通过，下次启动将使用此配置");
                }
            }
            case "recover":case "rollback":
                throw new Failure("UNSUPPORTED","Box 不再保存自动历史。可以从配置档案中选择，或导入你保存的配置。");
            default:throw new Failure("INPUT","不支持的服务操作");}
        return new JSONObject().put("running",running()).put("action",action);
    }
    static JSONObject enqueue(String type,JSONObject in) throws Exception {
        if(!moduleEnabled())throw new Failure("DISABLED","模块已停用，不能启动任务");String c=core(in.optString("core",setting("bin_name","clash")));JSONObject job=new JSONObject().put("id",id()).put("type",type).put("core",c).put("input",in).put("created",System.currentTimeMillis()).put("stage","queued").put("state","running").put("message","等待执行").put("settings_hash",digest(read(file("settings.ini"))));
        if(type.equals("maintenance")&&!Arrays.asList("upkernel","kernel-rollback","geox","upxui","upyq","upcurl","ctwap-check").contains(in.optString("action")))throw new Failure("INPUT","不支持的维护任务");
        try(Guard g=new Guard("metadata",true)){JSONArray recent=listJobs(60);for(int i=0;i<recent.length();i++){JSONObject j=recent.getJSONObject(i);if(j.optString("state").equals("running")&&j.optString("type").equals(type)&&j.optString("core").equals(c)&&json(file("run/jobs/"+j.getString("id")+".json")).optJSONObject("input").toString().equals(in.toString()))return new JSONObject().put("job_id",j.getString("id")).put("existing",true);}save(file("run/jobs/"+job.getString("id")+".json"),job);}
        File log=file("run/jobs/"+job.getString("id")+".worker.log");
        try{
            BoxDaemon.launchWorker(new ProcessBuilder(SHELL,file("scripts/box.api").getPath(),"worker",job.getString("id"))
                .redirectInput(new File("/dev/null")).redirectError(log));
        }catch(Exception error){
            job.put("state","failed");
            phase(job,"done","无法启动后台任务");
            throw error;
        }
        return new JSONObject().put("job_id",job.getString("id"));
    }
    static JSONArray listJobs(int limit) throws Exception {File folder=file("run/jobs");File[] files=folder.listFiles((dir,name)->name.matches("b_[a-f0-9]{32}\\.json"));JSONArray result=new JSONArray();if(files==null)return result;Arrays.sort(files,(a,b)->Long.compare(b.lastModified(),a.lastModified()));for(int i=0;i<Math.min(files.length,limit);i++){try{JSONObject j=json(files[i]);JSONObject input=j.optJSONObject("input");if(input!=null&&input.has("action"))j.put("action",input.getString("action"));j.remove("input");j.remove("settings_hash");j.remove("preview_basis");result.put(j);}catch(Exception ignored){}}return result;}
    static void phase(JSONObject job,String stage,String message) throws Exception {job.put("stage",stage).put("message",safe(message)).put("summary",safe(message)).put("updated",System.currentTimeMillis());save(file("run/jobs/"+job.getString("id")+".json"),job);}
    static void cancellation(JSONObject job) throws Exception {if(file("run/jobs/"+job.getString("id")+".cancel").exists()||!BoxDaemon.enabled())throw new Failure("CANCELLED","任务已取消，当前配置保持不变");}
    static String download(String url,File target,JSONObject job) throws Exception {
        URL u=validUrl(url);
        for(int redirect=0;redirect<5;redirect++){
            cancellation(job);
            HttpURLConnection c=(HttpURLConnection)u.openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent",job.optString("core").equals("clash")?"clash.meta/BoxForRoot":"sing-box/BoxForRoot");
            try{
                int status=c.getResponseCode();
                if(status>=300&&status<400){
                    String location=c.getHeaderField("Location");
                    if(location==null)throw new Failure("HTTP","重定向地址缺失");
                    u=validUrl(new URL(u,location).toString());
                    continue;
                }
                if(status<200||status>=300)throw new Failure("HTTP","下载失败，HTTP "+status);
                target.getParentFile().mkdirs();
                try(InputStream input=c.getInputStream();FileOutputStream out=new FileOutputStream(target)){
                    byte[] buf=new byte[8192];
                    int n,total=0;
                    while((n=input.read(buf))!=-1){
                        cancellation(job);
                        total+=n;
                        if(total>8*1024*1024)throw new Failure("LIMIT","订阅文件超过 8 MB");
                        out.write(buf,0,n);
                    }
                    if(total==0)throw new Failure("FORMAT","订阅内容为空");
                    out.getFD().sync();
                }
                String title=SubscriptionName.title(c.getHeaderField("Profile-Title"));
                return title.isEmpty()?SubscriptionName.filename(c.getHeaderField("Content-Disposition")):title;
            }finally{c.disconnect();}
        }
        throw new Failure("HTTP","重定向次数过多");
    }
    static void worker(String jobId) throws Exception {
        try(Guard queue=new Guard("worker",true)){
            File path=file("run/jobs/"+jobId+".json");
            JSONObject job=json(path);
            String type=job.getString("type");
            try{
                cancellation(job);
                initialize();
                if("1".equals(System.getenv("BOX_WORKER_FREEZER_ERROR")))
                    throw new Failure("BOX_FREEZER","后台任务未能脱离管理器冻结组，请检查 root 权限后重试");
                if(type.equals("subscription"))update(job);
                else if(type.equals("subscription-preview"))previewSubscription(job);
                else if(type.equals("subscription-add"))addSubscription(job);
                else maintenance(job);
                if(job.optInt("failed")>0)job.put("state",job.optInt("succeeded")>0?"partial":"failed");else job.put("state","success");phase(job,"done",job.optString("result","操作完成"));
            }catch(Throwable error){
                job.put("state",error instanceof Failure&&((Failure)error).code.equals("CANCELLED")?"cancelled":"failed")
                    .put("error_code",error instanceof Failure?((Failure)error).code:"ERROR");
                phase(job,"done",userMessage(error,type.startsWith("subscription-")));
            }
            try{
                if(job.getJSONObject("input").optBoolean("scheduled")){
                    try(Guard g=new Guard("metadata",true)){
                        JSONObject db=json(SUBS),s=db.getJSONObject("schedule");
                        if(!job.getString("state").equals("success")&&s.optInt("retry_count")<2)
                            s.put("retry_count",s.optInt("retry_count")+1).put("retry_at",System.currentTimeMillis()+300000);
                        else s.put("retry_count",0).put("retry_at",0);
                        s.put("last_job",jobId);
                        save(SUBS,db);
                    }
                }
            }catch(Exception error){
                logFailure("更新计划任务结果",error.getMessage());
            }
            cleanup();
        }
    }
    private static final String CACHE_ID="b_[a-f0-9]{32}";
    private static final String PREVIEW_NAME="preview-"+CACHE_ID+"\\.json";
    private static final Pattern CACHE_NAMES=Pattern.compile("(?<![a-zA-Z0-9_.-])(?:"
        +PREVIEW_NAME+"|"+CACHE_ID+"-"+CACHE_ID+"\\.json)(?![a-zA-Z0-9_.-])");
    private static final Pattern PENDING_NAMES=Pattern.compile(PREVIEW_NAME+"|(?:"
        +String.join("|",CORES)+")-"+CACHE_ID+"\\.json");
    private static final Pattern DOWNLOAD_NAMES=Pattern.compile("\\.download-("+CACHE_ID+")-"+CACHE_ID+"\\.tmp");

    static void cleanup() {
        try(Guard config=new Guard("configuration",true);Guard meta=new Guard("metadata",true)){
            cleanupManagedFiles(System.currentTimeMillis());
        }catch(Exception failure){
            // A cleanup failure cannot undo a completed config or subscription operation.
            logFailure("清理订阅缓存",failure.getMessage());
        }
    }

    private static void retainCacheReferences(File source,Set<String> retained) throws IOException {
        // Box names contain random IDs. Matching bounded basenames also covers
        // providers saved with relative paths or JSON-escaped directory separators.
        Matcher names=CACHE_NAMES.matcher(read(source));
        while(names.find())retained.add(names.group());
    }

    private static void retainCandidate(JSONObject entry,Set<String> pending,Set<String> cache) throws Exception {
        if(entry==null)return;
        File candidate=candidateFile(entry);
        pending.add(candidate.getName());
        retainCacheReferences(candidate,cache);
    }

    private static File[] cleanupFiles(String path) throws IOException {
        File dir=file(path);
        if(!dir.isDirectory())return new File[0];
        if(!dir.getCanonicalFile().equals(new File(ROOT.getCanonicalFile(),path)))
            throw new IOException("不清理重定向的目录："+path);
        File[] entries=dir.listFiles(f->Files.isRegularFile(f.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS));
        if(entries==null)throw new IOException("不能读取待清理目录："+path);
        return entries;
    }

    private static void removeManaged(File file) throws IOException {
        if(!file.delete()&&file.exists())throw new IOException("不能删除废弃文件："+file.getName());
    }

    static void cleanupManagedFiles(long now) throws Exception {
        Set<String> cache=new HashSet<>(),pending=new HashSet<>(),running=new HashSet<>(),previews=new HashSet<>();
        retainCacheReferences(SUBS,cache);
        retainCacheReferences(RUNTIME,cache);
        for(String c:CORES)retainCacheReferences(active(c),cache);
        for(File saved:cleanupFiles("profiles/saved"))retainCacheReferences(saved,cache);

        JSONObject entries=json(PROFILES).optJSONObject("pending");
        if(entries!=null)for(Iterator<String> it=entries.keys();it.hasNext();)
            retainCandidate(entries.getJSONObject(it.next()),pending,cache);
        // A prepared start may already have written new runtime files while the
        // old core (or a failed-start restore) still needs its previous providers.
        if(PREPARING.isFile()){
            retainCacheReferences(PREVIOUS,cache);
            retainCandidate(json(PREPARING).optJSONObject("entry"),pending,cache);
        }

        JSONArray sources=json(SUBS).optJSONArray("sources");
        Set<String> confirmed=new HashSet<>();
        if(sources!=null)for(int i=0;i<sources.length();i++)confirmed.add(sources.getJSONObject(i).getString("id"));
        List<File> jobs=new ArrayList<>();
        for(File path:cleanupFiles("run/jobs"))if(path.getName().matches(CACHE_ID+"\\.json")){
            jobs.add(path);
            String id=path.getName().substring(0,path.getName().length()-5);
            JSONObject job=json(path),preview=job.optJSONObject("preview");
            boolean inProgress="running".equals(job.optString("state"));
            if(inProgress)running.add(id);
            if("subscription-preview".equals(job.optString("type"))&&!confirmed.contains(id)
                &&(inProgress||"success".equals(job.optString("state"))&&preview!=null&&preview.optLong("expires_at")>now)){
                previews.add(id);
                cache.add("preview-"+id+".json");
                pending.add("preview-"+id+".json");
                // A preview candidate itself can depend on older node caches.
                retainCacheReferences(previewCandidate(id),cache);
            }
        }

        for(String dir:Arrays.asList("subscriptions/cache","clash/subscription/box-cache")){
            for(File f:cleanupFiles(dir)){
                String name=f.getName();
                Matcher download=DOWNLOAD_NAMES.matcher(name);
                if(CACHE_NAMES.matcher(name).matches()&&!cache.contains(name)||download.matches()&&!running.contains(download.group(1)))
                    removeManaged(f);
            }
        }
        for(File f:cleanupFiles("run/pending"))
            if(PENDING_NAMES.matcher(f.getName()).matches()&&!pending.contains(f.getName()))removeManaged(f);
        for(File f:cleanupFiles("run/requests"))
            if(f.getName().matches(CACHE_ID)&&f.lastModified()<now-172800000L)removeManaged(f);
        jobs.sort((a,b)->Long.compare(b.lastModified(),a.lastModified()));
        for(int i=60;i<jobs.size();i++){
            File path=jobs.get(i);
            String id=path.getName().substring(0,path.getName().length()-5);
            if(!running.contains(id)&&!previews.contains(id)){
                removeManaged(path);
                removeManaged(file("run/jobs/"+id+".worker.log"));
                removeManaged(file("run/jobs/"+id+".cancel"));
            }
        }
    }
    static JSONObject queueSubscriptionImport(JSONObject in,String type) throws Exception {
        String core=core(in.optString("core",setting("bin_name","clash")));
        String kind=in.optString("kind","");
        String url=in.getString("url").trim();
        validUrl(url);
        if(!core.equals("clash")&&!core.equals("sing-box"))
            throw new Failure("UNSUPPORTED","此内核不支持添加订阅，请导入本地配置。");
        if(!kind.isEmpty()&&!kind.equals("nodes")&&!kind.equals("full"))
            throw new Failure("INPUT","请选择节点列表或完整配置。");
        if(core.equals("sing-box")&&kind.equals("nodes"))
            throw new Failure("INPUT","sing-box 仅支持完整配置。");
        if(!binary(core).canExecute())
            throw new Failure("DEPENDENCY","请先到「设置 → 代理内核」安装对应内核，再检查订阅。");
        String name=in.optString("name").trim();
        if(name.length()>80)throw new Failure("INPUT","名称不能超过 80 个字符。");
        return enqueue(type,new JSONObject().put("core",core).put("kind",kind).put("url",url).put("name",name));
    }

    static JSONObject sourceByUrl(JSONArray sources,String core,String url) throws JSONException {
        for(int i=0;i<sources.length();i++){
            JSONObject source=sources.getJSONObject(i);
            if(core.equals(source.optString("core"))&&url.equals(source.optString("url")))return source;
        }
        return null;
    }

    static void addSubscription(JSONObject job) throws Exception {
        String c=job.getString("core"),id=validId(job.getString("id"));
        JSONObject input=job.getJSONObject("input");
        String url=input.getString("url");
        JSONObject existing=sourceByUrl(json(SUBS).getJSONArray("sources"),c,url);
        if(existing!=null){
            job.put("source_id",existing.getString("id")).put("result","订阅已在列表中。如需重新下载，请点该订阅的「更新」。");
            return;
        }
        File downloaded=file(cacheDir(c)+"/.download-"+id+"-"+id+".tmp");
        try {
            phase(job,"download","正在下载订阅。");
            String headerName=download(url,downloaded,job);
            phase(job,"validate","正在校验订阅。");
            Map<String,Object> content=loadYaml(read(downloaded));
            String kind=identifySubscription(content,c,input.optString("kind"));
            if(kind.equals("nodes")){
                atomic(downloaded,dumpYaml(Collections.singletonMap("proxies",content.get("proxies"))),0600);
                validate(downloaded,c);
            }else checkSource(downloaded,c);
            cancellation(job);
            try(Guard metadata=new Guard("metadata",true)){
                JSONObject db=json(SUBS);
                JSONArray sources=db.getJSONArray("sources");
                existing=sourceByUrl(sources,c,url);
                if(existing!=null){
                    job.put("source_id",existing.getString("id")).put("result","订阅已在列表中。");
                    return;
                }
                if(sources.length()>=64)throw new Failure("LIMIT","最多支持 64 个订阅源。");
                File matched=matchingCache(c,downloaded,new JSONObject(),sources);
                File published=null;
                if(matched==null){
                    File target=file(cacheDir(c)+"/"+id+"-"+id()+".json");
                    if(!downloaded.renameTo(target))throw new IOException("无法保存已校验的订阅");
                    matched=published=target;
                }
                try{
                    String detected=SubscriptionName.detect(validUrl(url),headerName,content);
                    String custom=input.optString("name").trim();
                    String name=custom.isEmpty()?SubscriptionName.unique(detected,sources,id):custom;
                    // A new node list must not join an existing collection automatically.
                    JSONObject source=previewSource(job,name,kind,matched,!hasEnabledSource(sources,c))
                        .put("auto_name",custom.isEmpty());
                    sources.put(source);
                    db.put("revision",db.optLong("revision")+1);
                    save(SUBS,db);
                }catch(Exception failure){
                    if(published!=null)published.delete();
                    throw failure;
                }
                job.put("source_id",id).put("result","订阅已添加。当前代理配置未更改。");
            }
        }finally{downloaded.delete();}
    }

    // A complete configuration's routing or runtime fields cannot be stripped
    // by selecting the node-list option, even if its routing fields are invalid.
    static String identifySubscription(Map<String,Object> data,String core,String requested) throws Failure {
        if(core.equals("sing-box")){
            Object outbounds=data.get("outbounds");
            if(!(outbounds instanceof List)||((List<?>)outbounds).isEmpty())
                throw new Failure("FORMAT","订阅未返回可用的 sing-box 完整配置。");
            return "full";
        }
        List<String> completeFields=Arrays.asList("proxy-groups","proxy-providers","rules","rule-providers",
            "tun","dns","mode","mixed-port","port","socks-port","redir-port","tproxy-port","listeners",
            "external-controller","external-ui","secret","hosts","profile","sniffer","allow-lan","ipv6","log-level");
        boolean complete=!Collections.disjoint(data.keySet(),completeFields);
        boolean nodes=data.get("proxies") instanceof List&&!((List<?>)data.get("proxies")).isEmpty();
        if(complete&&requested.equals("nodes"))
            throw new Failure("FORMAT","订阅包含完整配置，不能只导入节点；请选择完整配置。");
        if(complete){
            for(String key:Arrays.asList("proxies","proxy-groups","rules")){
                if(data.containsKey(key)&&!(data.get(key) instanceof List))
                    throw new Failure("FORMAT","完整配置中的 "+key+" 格式不正确。");
            }
            for(String key:Arrays.asList("proxy-providers","rule-providers","tun","dns")){
                if(data.containsKey(key)&&!(data.get(key) instanceof Map))
                    throw new Failure("FORMAT","完整配置中的 "+key+" 格式不正确。");
            }
            if(!nodes&&!(data.get("proxy-providers") instanceof Map&& !((Map<?,?>)data.get("proxy-providers")).isEmpty())
                    &&!(data.get("rules") instanceof List&& !((List<?>)data.get("rules")).isEmpty()))
                throw new Failure("FORMAT","完整配置没有可使用的节点、节点提供者或规则。");
            return "full";
        }
        if(nodes){
            if(requested.equals("full"))return "full";
            if(requested.equals("nodes")||data.size()==1)return "nodes";
            throw new Failure("SUBSCRIPTION_TYPE_REQUIRED","无法确认这是纯节点列表还是完整配置，请选择订阅类型后重试。");
        }
        throw new Failure("FORMAT","链接未返回可用订阅，请检查地址或服务端格式。");
    }

    static File previewCache(String core,String id) {
        return file((core.equals("clash")?"clash/subscription/box-cache/":"subscriptions/cache/")+"preview-"+id+".json");
    }

    static File previewCandidate(String id) {
        return file("run/pending/preview-"+id+".json");
    }

    static String previewBasis(String core,JSONObject db,String profiles) throws Exception {
        JSONArray caches=new JSONArray(),sources=db.getJSONArray("sources");
        for(int i=0;i<sources.length();i++){
            JSONObject source=sources.getJSONObject(i);
            if(participates(core,"nodes",source))
                caches.put(source.getString("id")).put(source.optString("cache"));
        }
        // A preview is tied to the selection, pending version and files used
        // to construct the candidate, but not to scheduler heartbeat changes.
        File bin=binary(core);
        JSONArray basis=new JSONArray().put(db.optLong("revision")).put(caches).put(profiles)
            .put(bin.getCanonicalPath()).put(bin.length()).put(bin.lastModified())
            .put(read(active(core))).put(read(file("settings.ini")))
            .put(read(file("package.list.cfg"))).put(read(file("gid.list.cfg"))).put(read(file("ap.list.cfg")));
        return digest(basis.toString());
    }

    static JSONObject previewSource(JSONObject job,String name,String kind,File cached,boolean active) throws Exception {
        long now=System.currentTimeMillis();
        // A standby node list would otherwise be merged into the current node
        // collection on the next refresh. Enable it only on explicit request.
        return new JSONObject().put("id",job.getString("id")).put("name",name)
            .put("url",job.getJSONObject("input").getString("url")).put("core",job.getString("core"))
            .put("kind",kind).put("cache",cached.getCanonicalPath()).put("enabled",active||kind.equals("full"))
            .put("auto",false).put("strict_type",true).put("state","cached")
            .put("last_attempt",now).put("last_success",now);
    }

    static void previewSubscription(JSONObject job) throws Exception {
        String core=job.getString("core"),id=validId(job.getString("id"));
        JSONObject input=job.getJSONObject("input");
        URL url=validUrl(input.getString("url"));
        File cached=previewCache(core,id),generated=null,target=previewCandidate(id);
        try{
            phase(job,"download","正在下载订阅，暂不改变当前配置。");
            String headerName=download(url.toString(),cached,job);
            phase(job,"validate","正在识别和验证订阅。");
            Map<String,Object> data=loadYaml(read(cached));
            String kind=identifySubscription(data,core,input.optString("kind",""));
            if(kind.equals("nodes"))atomic(cached,dumpYaml(Collections.singletonMap("proxies",data.get("proxies"))),0600);
            JSONObject db=json(SUBS);
            String name=SubscriptionName.unique(SubscriptionName.detect(url,headerName,data),db.getJSONArray("sources"),id);
            String profiles=read(PROFILES),basis=previewBasis(core,db,profiles);
            JSONObject selected=new JSONObject();
            if(kind.equals("full"))selected.put(core,id);
            db.getJSONArray("sources").put(previewSource(job,name,kind,cached,true));
            generated=generate(core,db,selected);
            if(generated==null)throw new Failure("FORMAT","订阅不能生成配置。");
            checkSource(generated,core);
            cancellation(job);
            if(!basis.equals(previewBasis(core,json(SUBS),read(PROFILES))))
                throw new Failure("CHANGED","待应用配置或订阅在检查期间发生了变化，请重新检查。");
            target.getParentFile().mkdirs();
            if(!generated.renameTo(target))throw new IOException("无法保存订阅预览");
            String summary=kind.equals("nodes")?"验证通过。用作当前配置时保留本地规则，将节点加入「Box订阅」代理组。"
                :"验证通过。用作当前配置时将暂存这份完整配置，不会立即切换运行中的代理。";
            JSONObject preview=new JSONObject().put("id",id).put("name",name).put("core",core).put("kind",kind)
                .put("summary",summary).put("expires_at",System.currentTimeMillis()+1800000L);
            Object nodes=data.get(core.equals("clash")?"proxies":"outbounds"),rules=data.get("rules");
            if(core.equals("clash")&&nodes instanceof List)preview.put("node_count",((List<?>)nodes).size());
            if(rules instanceof List)preview.put("rule_count",((List<?>)rules).size());
            job.put("preview",preview).put("preview_basis",basis).put("result",summary);
        }catch(Exception e){
            cached.delete();
            target.delete();
            throw e;
        }finally{
            if(generated!=null&&generated.exists())generated.delete();
        }
    }

    static JSONObject confirmSubscription(JSONObject in) throws Exception {
        String id=validId(in.getString("id"));
        boolean useNow=in.optBoolean("use_now",false);
        try(Guard config=new Guard("configuration",true);Guard g=new Guard("metadata",true)){
            guardIdle();
            JSONObject job=json(file("run/jobs/"+id+".json")),preview=job.optJSONObject("preview");
            if(!job.optString("type").equals("subscription-preview")||!job.optString("state").equals("success")
                    ||preview==null||preview.optLong("expires_at")<=System.currentTimeMillis())
                throw new Failure("CHANGED","检查结果已失效，请重新检查订阅。");
            String core=job.getString("core"),kind=preview.getString("kind");
            String name=in.optString("name",preview.getString("name")).trim();
            if(name.isEmpty()||name.length()>80)throw new Failure("INPUT","名称需为 1–80 个字符。");
            File cached=previewCache(core,id),candidate=previewCandidate(id);
            if(!cached.isFile())throw new Failure("CHANGED","订阅下载文件已清理，请重新检查。");
            String before=read(SUBS),profiles=read(PROFILES);
            JSONObject db=new JSONObject(before),profile=new JSONObject(profiles);
            JSONArray sources=db.getJSONArray("sources");
            for(int i=0;i<sources.length();i++){
                if(id.equals(sources.getJSONObject(i).optString("id")))
                    throw new Failure("CHANGED","这次检查已经确认，请在订阅页查看。");
            }
            if(sources.length()>=64)throw new Failure("LIMIT","最多支持 64 个订阅源。");
            if(useNow){
                if(!core.equals(setting("bin_name","clash")))
                    throw new Failure("CHANGED","当前内核已改变，请切换回待应用的内核再检查订阅。");
                JSONObject previous=profile.getJSONObject("pending").optJSONObject(core);
                if(previous!=null&&"local".equals(previous.optString("source")))
                    throw new Failure("BUSY","已有本地配置待应用，请先处理该配置，或将此订阅存为备用。");
                if(!candidate.isFile()||!job.optString("preview_basis").equals(previewBasis(core,db,profiles)))
                    throw new Failure("CHANGED","配置或订阅在检查后发生了变化，请重新检查。");
            }
            sources.put(previewSource(job,name,kind,cached,useNow).put("auto_name",name.equals(preview.getString("name"))));
            if(useNow){
                String owner=kind.equals("full")?id:"nodes";
                select(profile,core,kind.equals("full")?id:"");
                profile.getJSONObject("pending").put(core,new JSONObject().put("source",owner)
                    .put("path",candidate.getCanonicalPath()).put("created",System.currentTimeMillis())
                    .put("members",subscriptionMembers(core,owner,sources)));
            }
            db.put("revision",db.optLong("revision")+1);
            save(SUBS,db);
            if(useNow)try{save(PROFILES,profile);}catch(Exception failure){
                atomic(SUBS,before,0600);
                throw failure;
            }
            if(!useNow)candidate.delete();
            return new JSONObject().put("source_id",id).put("pending",useNow)
                .put("summary",useNow?"配置已暂存。可在概览启动或应用。":"已存为备用，当前配置未更改。");
        }
    }

    static boolean sameFileContents(File first,File second) throws IOException {
        if(!first.isFile()||!second.isFile()||first.length()!=second.length())return false;
        try(DataInputStream a=new DataInputStream(new FileInputStream(first));DataInputStream b=new DataInputStream(new FileInputStream(second))){
            byte[] left=new byte[8192],right=new byte[8192];
            for(long remaining=first.length();remaining>0;){
                int length=(int)Math.min(remaining,left.length);
                a.readFully(left,0,length);
                b.readFully(right,0,length);
                for(int i=0;i<length;i++)if(left[i]!=right[i])return false;
                remaining-=length;
            }
            return true;
        }
    }

    static File matchingCache(String core,File downloaded,JSONObject source,JSONArray sources) throws Exception {
        // Prefer this source's current path to keep existing config references stable.
        File previous=matchingCacheFile(downloaded,source);
        if(previous!=null)return previous;
        for(int i=0;i<sources.length();i++){
            JSONObject item=sources.getJSONObject(i);
            if(core.equals(item.optString("core"))&&item!=source){
                File match=matchingCacheFile(downloaded,item);
                if(match!=null)return match;
            }
        }
        // A provider may have gone back to the bytes still in use by the
        // running config while the source currently points to a newer cache.
        for(File cached:cleanupFiles(cacheDir(core))){
            String name=cached.getName();
            if(!name.startsWith("preview-")&&CACHE_NAMES.matcher(name).matches()&&sameFileContents(downloaded,cached))
                return cached;
        }
        return null;
    }

    private static File matchingCacheFile(File downloaded,JSONObject source) throws Exception {
        if(!source.has("cache"))return null;
        File existing;
        try{existing=cache(source.getString("cache"));}
        catch(Failure missing){if(!"CONFIG".equals(missing.code))throw missing;return null;}
        return sameFileContents(downloaded,existing)?existing:null;
    }

    static void update(JSONObject job) throws Exception {
        String c=job.getString("core"),requested=job.getJSONObject("input").optString("id","all");
        String originalProfiles=read(PROFILES),profileAtStart=digest(originalProfiles);
        JSONObject profile=new JSONObject(originalProfiles),snapshot=json(SUBS),selected=profile.getJSONObject("active_full");
        String owner=selected.optString(c,"nodes");
        JSONArray sources=snapshot.getJSONArray("sources"),results=new JSONArray();
        int good=0,bad=0;
        boolean selectedUpdated=false;
        for(int i=0;i<sources.length();i++){JSONObject source=sources.getJSONObject(i);if(!source.optBoolean("enabled")||!source.getString("core").equals(c)||!requested.equals("all")&&!source.getString("id").equals(requested)||job.getJSONObject("input").optBoolean("scheduled")&&!source.optBoolean("auto"))continue;
            String sid=validId(source.getString("id"));
            String cacheDir=cacheDir(c);
            File downloaded=file(cacheDir+"/.download-"+job.getString("id")+"-"+sid+".tmp");
            JSONObject result=new JSONObject().put("id",sid).put("name",source.getString("name"));
            try{
                phase(job,"download","下载："+source.getString("name"));
                String headerName=download(source.getString("url"),downloaded,job);
                phase(job,"validate","验证："+source.getString("name"));
                Map<String,Object> content=loadYaml(read(downloaded));
                String detected=SubscriptionName.detect(validUrl(source.getString("url")),headerName,content);
                if(c.equals("clash")){
                    if(source.optBoolean("strict_type"))identifySubscription(content,c,source.getString("kind"));
                    if(source.getString("kind").equals("nodes")){
                        Object proxies=content.get("proxies");
                        if(!(proxies instanceof List)||((List<?>)proxies).isEmpty())
                            throw new Failure("FORMAT","节点订阅需要包含非空 proxies 数组");
                        atomic(downloaded,dumpYaml(Collections.singletonMap("proxies",proxies)),0644);
                        validate(downloaded,c);
                    }else{
                        if(!(content.get("proxies") instanceof List)&&!(content.get("proxy-providers") instanceof Map)
                                &&!(content.get("proxy-groups") instanceof List)&&!(content.get("rules") instanceof List))
                            throw new Failure("FORMAT","订阅未返回有效完整配置，可能是登录或接口错误信息");
                        checkSource(downloaded,c);
                    }
                }else{
                    if(json(downloaded).optJSONArray("outbounds")==null)throw new Failure("FORMAT","sing-box 完整配置必须包含 outbounds 数组");
                    validate(downloaded,c);
                }
                try(Guard g=new Guard("metadata",true)){
                    JSONObject live=json(SUBS),s=find(live,sid);
                    if(!s.optBoolean("enabled")||!s.getString("url").equals(source.getString("url"))
                            ||!s.getString("kind").equals(source.getString("kind"))||!s.getString("core").equals(c))
                        throw new Failure("CHANGED","订阅已被编辑，请重新更新");
                    File matched=matchingCache(c,downloaded,s,live.getJSONArray("sources")),published=null;
                    try{
                        if(matched==null){
                            published=file(cacheDir+"/"+sid+"-"+id()+".json");
                            if(!downloaded.renameTo(published)){
                                published=null;
                                throw new IOException("无法保存已验证的订阅");
                            }
                            matched=published;
                        }
                        String path=matched.getCanonicalPath();
                        boolean unchanged=path.equals(s.optString("cache"));
                        long now=System.currentTimeMillis();
                        s.put("cache",path).put("last_attempt",now).put("last_success",now);
                        if(SubscriptionName.automatic(s)&&(!detected.isEmpty()||!s.has("auto_name"))){
                            String name=SubscriptionName.unique(detected,live.getJSONArray("sources"),sid);
                            s.put("name",name).put("auto_name",true);
                            result.put("name",name);
                        }
                        if(!unchanged||"failed".equals(s.optString("state")))s.put("state","cached");
                        s.remove("message");
                        s.remove("summary");
                        s.remove("update_failed");
                        save(SUBS,live);
                    }catch(Exception failure){
                        if(published!=null)published.delete();
                        throw failure;
                    }
                    if(participates(c,owner,s))selectedUpdated=true;
                }
                cleanup();
                good++;
                result.put("ok",true);
            }catch(Exception e){
                if(e instanceof Failure&&((Failure)e).code.equals("CANCELLED"))throw e;
                bad++;
                downloaded.delete();
                String message=userMessage(e,true);
                result.put("ok",false).put("message",message).put("summary",message);
                try(Guard g=new Guard("metadata",true)){
                    JSONObject live=json(SUBS);
                    if(live.optLong("revision")==snapshot.optLong("revision")){
                        find(live,sid).put("last_attempt",System.currentTimeMillis()).put("state","failed").put("message",message).put("summary",message);
                        save(SUBS,live);
                    }
                }
            }finally{downloaded.delete();}
            results.put(result);job.put("results",results).put("succeeded",good).put("failed",bad);
        }
        if(results.length()==0)throw new Failure("EMPTY","没有可更新的启用订阅");
        if(good>0){
            cancellation(job);
            // Updating an alternate source must never reapply an older cache
            // of the selected source, even during a partial batch failure.
            if(!selectedUpdated){
                job.put("result",bad>0?"部分更新失败，其余订阅已缓存，当前配置保持不变":"订阅已缓存，当前配置保持不变");
                return;
            }
            JSONObject prior=profile.getJSONObject("pending").optJSONObject(c);
            if(prior!=null&&"local".equals(prior.optString("source"))){
                job.put("result","订阅已缓存，请先处理待应用的本地配置，再更新订阅");
                return;
            }
            JSONObject current=json(SUBS);
            if(current.optLong("revision")!=snapshot.optLong("revision"))
                throw new Failure("CHANGED","订阅已改变，请重新更新生成配置");
            if(!digest(read(file("settings.ini"))).equals(job.getString("settings_hash")))
                throw new Failure("CHANGED","模块设置已改变；订阅已缓存，请重新更新生成配置");
            phase(job,"generate","生成并校验待应用配置");
            File candidate=generate(c,current,selected);
            if(candidate==null){
                job.put("result","候选订阅已缓存；请选择当前完整配置来源");
                return;
            }
            File staged;
            try{
                staged=stage(c,candidate,owner,profileAtStart,current);
            }finally{candidate.delete();}
            cleanup();
            if(staged==null){
                job.put("result",bad>0?"部分更新失败，当前配置内容未变。":"订阅已检查，配置内容未变，无需重新应用。");
                return;
            }
            boolean applied=false;
            if(running()&&setting("bin_name","clash").equals(c)&&snapshot.getJSONObject("schedule").getBoolean("auto_apply")&&c.equals("clash")){
                phase(job,"apply","应用有效配置");
                applied=BoxDaemon.applySubscription(staged);
            }
            if(applied)job.put("result",bad>0?"部分更新成功，有效配置已应用":"订阅更新完成，配置已生效");
            else job.put("result",bad>0?"部分更新成功，配置待应用；代理状态未改变":"订阅已验证并保存，待手动启动或应用");
        }
        else job.put("result","订阅更新失败，现有配置未更改。");
    }
    static String cacheDir(String core) {
        return core.equals("clash")?"clash/subscription/box-cache":"subscriptions/cache";
    }
    static File generate(String c,JSONObject db,JSONObject selected) throws Exception {
        JSONArray a=db.getJSONArray("sources");
        String full=selected.optString(c,"");
        File out=newCandidate();
        if(!full.isEmpty()){
            JSONObject source=find(db,full);
            if(!source.optBoolean("enabled")||!source.has("cache"))return null;
            String text=read(cache(source.getString("cache")));
            atomic(out,mihomo(c)?subscriptionSource(text):text,0644);
            return out;
        }
        if(!c.equals("clash"))return null;
        // Always start from the editable source, including edits after the
        // previous update. Only rebuild this manager's generated providers.
        Map<String,Object> config=loadYaml(read(active(c)));
        if(!config.containsKey("proxy-groups")){
            config.putIfAbsent("rules",Collections.singletonList("MATCH,Box订阅"));
            config.putIfAbsent("mode","rule");
            config.putIfAbsent("mixed-port",7890);
        }
        Map<String,Object> providers=section(config,"proxy-providers");
        providers.keySet().removeIf(key->key.matches("box_b_[a-f0-9]{32}"));
        List<String> use=new ArrayList<>();
        for(int i=0;i<a.length();i++){
            JSONObject s=a.getJSONObject(i);
            if(!participates(c,"nodes",s)||!s.has("cache"))continue;
            String name="box_"+validId(s.getString("id"));
            File cached=cache(s.getString("cache"));
            Map<String,Object> provider=new LinkedHashMap<>(),health=new LinkedHashMap<>();
            health.put("enable",true);
            health.put("url","https://www.gstatic.com/generate_204");
            health.put("interval",300);
            provider.put("type","file");
            provider.put("path",cached.getCanonicalPath());
            provider.put("health-check",health);
            providers.put(name,provider);
            use.add(name);
        }
        if(use.isEmpty())return null;
        addGroup(config,use);
        atomic(out,dumpYaml(config),0644);
        return out;
    }
    @SuppressWarnings("unchecked")
    static void addGroup(Map<String,Object> config,List<String> use) throws Failure {
        Object groups=config.getOrDefault("proxy-groups",Collections.emptyList());
        if(!(groups instanceof List))throw new Failure("FORMAT","proxy-groups 必须是列表");
        List<Map<String,Object>> next=new ArrayList<>();
        for(Object item:(List<?>)groups){
            if(!(item instanceof Map))throw new Failure("FORMAT","代理组格式无效");
            Map<String,Object> group=new LinkedHashMap<>((Map<String,Object>)item);
            if("Box订阅".equals(group.get("name")))continue;
            if("select".equals(group.get("type"))){
                List<Object> proxies=new ArrayList<>((List<?>)group.getOrDefault("proxies",Collections.emptyList()));
                if(!proxies.contains("Box订阅"))proxies.add("Box订阅");
                group.put("proxies",proxies);
            }
            next.add(group);
        }
        Map<String,Object> group=new LinkedHashMap<>();
        group.put("name","Box订阅");
        group.put("type","select");
        group.put("use",use);
        next.add(group);
        config.put("proxy-groups",next);
    }
    static File cache(String path) throws Exception {File f=new File(path);if((!f.getCanonicalPath().startsWith(file("subscriptions/cache").getCanonicalPath()+File.separator)&&!f.getCanonicalPath().startsWith(file("clash/subscription/box-cache").getCanonicalPath()+File.separator))||!f.isFile())throw new Failure("CONFIG","订阅缓存路径无效");return f;}
    static void copyBinary(File source,File target) throws Exception {
        target.getParentFile().mkdirs();File temp=File.createTempFile(".binary-",".tmp",target.getParentFile());try{try(InputStream input=new FileInputStream(source);FileOutputStream output=new FileOutputStream(temp)){byte[] buf=new byte[8192];int n;while((n=input.read(buf))!=-1)output.write(buf,0,n);output.getFD().sync();}Os.chmod(temp.getPath(),0700);if(target.exists()){StructStat stat=Os.stat(target.getPath());Os.chmod(temp.getPath(),stat.st_mode&0777);Os.chown(temp.getPath(),stat.st_uid,stat.st_gid);}if(!temp.renameTo(target))throw new IOException("无法保存内核备份");}finally{temp.delete();}}
    static void maintenance(JSONObject job) throws Exception {
        String action=job.getJSONObject("input").getString("action"),c=job.getString("core");if(!setting("bin_name","clash").equals(c))throw new Failure("CHANGED","内核已切换，请重新提交维护任务");phase(job,"download","执行维护任务："+action);
        boolean kernel=action.equals("upkernel")||action.equals("kernel-rollback");File old=file("backup/kernel-"+c),target=binary(c).getCanonicalFile();
        if(kernel){if(running())throw new Failure("RUNNING","请先停止服务再维护内核");file("run/box.pid").delete();if(action.equals("kernel-rollback")){if(!old.isFile())throw new Failure("NOT_FOUND","没有内核升级前的备份");copyBinary(old,target);require(exec(20,target.getPath(),c.equals("clash")?"-v":"version"),"恢复的内核不可执行");job.put("result","已恢复升级前内核，服务保持停止");return;}if(target.isFile())copyBinary(target,old);}
        if(action.equals("ctwap-check")){
            JSONObject dns=ctwapStatus(script("ctwap-dns.sh","--status"));
            job.put("result",ctwapSummary(dns));
            return;
        }
        Result r=script("box.tool",action);
        try{require(r,"维护失败");if(kernel)require(exec(20,binary(c).getPath(),c.equals("clash")?"-v":"version"),"新内核不可执行");}catch(Exception e){if(kernel&&old.isFile())copyBinary(old,target);throw e;}
        if(action.equals("upyq")||action.equals("upcurl")){
            JSONObject status=toolStatus(action.substring(2));
            if(!"box".equals(status.optString("origin"))||!"available".equals(status.optString("state")))
                throw new Failure("DEPENDENCY","模块版工具安装后无法运行。请重试，或在「日志与诊断」查看详情。");
        }
        job.put("log",safe(r.text)).put("result",maintenanceSummary(action));
    }
    static String maintenanceSummary(String action) {
        switch(action){
            case "upkernel":return "内核已更新，代理仍处于停止状态。";
            case "geox":return "Geo 数据更新完成。";
            case "upxui":return "内核面板更新完成。";
            case "upyq":return "yq 已就绪。";
            case "upcurl":return "curl 已就绪。";
            default:return "维护完成。";
        }
    }
    static long next(String expression,long after) throws Exception {
        String[] fields=expression.trim().split("\\s+");if(fields.length!=5)throw new Failure("CRON","更新计划需要五段 cron 表达式");int[] max={59,23,31,12,7},min={0,0,1,1,0};boolean[][] allowed=new boolean[5][];for(int i=0;i<5;i++){allowed[i]=new boolean[max[i]+1];for(String term:fields[i].split(",")){String[] step=term.split("/",-1);if(step.length>2)throw new Failure("CRON","无效的计划步长");int stride=step.length==2?number(step[1],1,max[i]+1):1;String[] range=step[0].split("-",-1);int begin,end;if(step[0].equals("*")){begin=min[i];end=max[i];}else{begin=number(range[0],min[i],max[i]);end=range.length==2?number(range[1],begin,max[i]):step.length==2?max[i]:begin;if(range.length>2)throw new Failure("CRON","无效的计划范围");}for(int n=begin;n<=end;n+=stride)allowed[i][n]=true;}}
        Calendar cal=Calendar.getInstance();cal.setTimeInMillis(after);cal.set(Calendar.SECOND,0);cal.set(Calendar.MILLISECOND,0);cal.add(Calendar.MINUTE,1);
        for(int n=0;n<527040;n++,cal.add(Calendar.MINUTE,1)){int dow=cal.get(Calendar.DAY_OF_WEEK)-1;boolean day=allowed[2][cal.get(Calendar.DAY_OF_MONTH)],week=allowed[4][dow]||(dow==0&&allowed[4][7]);boolean dates=fields[2].equals("*")?week:fields[4].equals("*")?day:day||week;if(allowed[0][cal.get(Calendar.MINUTE)]&&allowed[1][cal.get(Calendar.HOUR_OF_DAY)]&&allowed[3][cal.get(Calendar.MONTH)+1]&&dates)return cal.getTimeInMillis();}throw new Failure("CRON","一年内没有可执行的更新时间");
    }
    static int number(String s,int min,int max) throws Failure {try{if(!s.matches("[0-9]+"))throw new Exception();int n=Integer.parseInt(s);if(n<min||n>max)throw new Exception();return n;}catch(Exception e){throw new Failure("CRON","更新计划包含无效数值");}}
    static void scheduleTick() throws Exception {
        long now=System.currentTimeMillis();
        JSONObject db,s;
        try(Guard g=new Guard("metadata",true)){
            db=json(SUBS);
            s=db.getJSONObject("schedule");
            if(!s.getBoolean("enabled"))return;
            save(file("run/scheduler/status.json"),new JSONObject().put("heartbeat",now).put("pid",android.os.Process.myPid()));
            boolean retry=s.optLong("retry_at")>0&&s.optLong("retry_at")<=now;
            if(s.optLong("next_at")>now&&!retry)return;
            s.put("next_at",next(s.getString("cron"),now)).put("retry_at",0);
            save(SUBS,db);
        }
        Set<String> cores=new HashSet<>();
        JSONArray a=db.getJSONArray("sources");
        for(int i=0;i<a.length();i++){
            JSONObject source=a.getJSONObject(i);
            if(source.optBoolean("enabled")&&source.optBoolean("auto"))cores.add(source.getString("core"));
        }
        for(String c:cores)enqueue("subscription",new JSONObject().put("core",c).put("scheduled",true));
        if(s.optBoolean("geo"))enqueue("maintenance",new JSONObject().put("core",setting("bin_name","clash")).put("action","geox").put("scheduled",true));
    }
    static String ctwapAddresses(String primary,String secondary) throws Failure {
        primary=primary.trim();
        secondary=secondary.trim();
        if(!ctwapIPv4(primary)||(!secondary.isEmpty()&&!ctwapIPv4(secondary)))
            throw new Failure("INPUT","请输入有效的 IPv4 DNS 地址，例如 223.5.5.5；备用地址可以留空。");
        if(primary.equals(secondary))throw new Failure("INPUT","首选和备用 DNS 不能相同。");
        return secondary.isEmpty()?primary:primary+" "+secondary;
    }

    static boolean ctwapIPv4(String value) {
        String[] parts=value.split("\\.",-1);
        if(parts.length!=4||value.equals("0.0.0.0")||value.equals("255.255.255.255"))return false;
        for(String part:parts)
            if(!part.matches("0|[1-9][0-9]{0,2}")||Integer.parseInt(part)>255)return false;
        int first=Integer.parseInt(parts[0]);
        return first!=0&&first!=127&&first<224;
    }

    static JSONObject ctwapStatus(Result result) throws Exception {
        require(result,"无法读取 ctwap DNS 状态");
        JSONObject data=new JSONObject();
        for(String line:result.text.split("\n")){
            int split=line.indexOf('=');
            if(split<0)continue;
            String key=line.substring(0,split),value=line.substring(split+1).trim();
            switch(key){
                case "state":case "reason":case "network":case "transport":case "extra":data.put(key,value);break;
                case "current":case "preferred":
                    data.put(key,new JSONArray(value.isEmpty()?Collections.emptyList():Arrays.asList(value.split(" "))));
                    break;
            }
        }
        if(!data.has("state")||!data.has("current")||!data.has("preferred"))
            throw new Failure("CONFIG","Box 未能读取 DNS 状态，请刷新后重试。");
        String state=data.getString("state");
        String transport=data.optString("transport","");
        String extra=data.optString("extra","");
        if(transport.isEmpty()){
            if(state.equals("no_network"))transport="none";
            else if(!state.equals("not_ctwap"))transport="mobile";
            else transport="unknown";
        }
        if(extra.isEmpty()&&!state.equals("not_ctwap")&&!state.equals("no_network"))extra="ctwap";
        data.put("transport",transport).put("extra",extra);
        return data;
    }

    static JSONObject unavailableNetworkSummary() throws JSONException {
        return new JSONObject()
            .put("type","unknown")
            .put("extra","")
            .put("is_ctwap",false)
            .put("ctwap_state","unavailable")
            .put("ctwap_reason","unavailable")
            .put("ctwap_network","")
            .put("ctwap_current",new JSONArray())
            .put("ctwap_preferred",new JSONArray());
    }

    static JSONObject networkSummary(JSONObject dns) throws JSONException {
        String state=dns.optString("state","unavailable");
        String transport=dns.optString("transport","unknown");
        if(transport.isEmpty())transport="unknown";
        String extra=dns.optString("extra","");
        boolean isCtwap=!state.equals("not_ctwap")&&!state.equals("no_network")&&!state.equals("unavailable");
        JSONArray current=dns.optJSONArray("current");
        JSONArray preferred=dns.optJSONArray("preferred");
        return new JSONObject()
            .put("type",transport)
            .put("extra",extra)
            .put("is_ctwap",isCtwap)
            .put("ctwap_state",state)
            .put("ctwap_reason",dns.optString("reason",""))
            .put("ctwap_network",dns.optString("network",""))
            .put("ctwap_current",current!=null?current:new JSONArray())
            .put("ctwap_preferred",preferred!=null?preferred:new JSONArray());
    }

    static JSONObject networkSummary() throws JSONException {
        try{
            File script=file("scripts/ctwap-dns.sh");
            if(!script.isFile())return unavailableNetworkSummary();
            Result r=exec(4,SHELL,script.getPath(),"--status");
            if(r.code!=0)return unavailableNetworkSummary();
            return networkSummary(ctwapStatus(r));
        }catch(Exception ignored){
            return unavailableNetworkSummary();
        }
    }

    static String readTail(File f,int maxBytes) throws IOException {
        if(!f.isFile())return "";
        try(RandomAccessFile raf=new RandomAccessFile(f,"r")){
            long len=raf.length();
            long start=Math.max(0L,len-maxBytes);
            raf.seek(start);
            byte[] buf=new byte[(int)(len-start)];
            raf.readFully(buf);
            return new String(buf,StandardCharsets.UTF_8);
        }
    }

    static String extractLogMessage(String line) {
        String cleaned=safe(line).trim();
        int idx=cleaned.indexOf("msg=");
        String msg;
        if(idx>=0){
            String rest=cleaned.substring(idx+4);
            if(rest.startsWith("\"")){
                StringBuilder sb=new StringBuilder();
                boolean escaped=false;
                for(int i=1;i<rest.length();i++){
                    char c=rest.charAt(i);
                    if(escaped){sb.append(c);escaped=false;}
                    else if(c=='\\'){escaped=true;}
                    else if(c=='"'){break;}
                    else sb.append(c);
                }
                msg=sb.toString().trim();
            }else{
                msg=rest.trim();
            }
        }else{
            msg=cleaned;
        }
        return msg.length()>160?msg.substring(0,160):msg;
    }

    static int queryClashConnections(int port,String secret) {
        HttpURLConnection conn=null;
        try{
            conn=(HttpURLConnection)new URL("http://127.0.0.1:"+port+"/connections").openConnection(Proxy.NO_PROXY);
            conn.setConnectTimeout(800);
            conn.setReadTimeout(800);
            conn.setRequestMethod("GET");
            if(secret!=null&&!secret.isEmpty())conn.setRequestProperty("Authorization","Bearer "+secret);
            if(conn.getResponseCode()!=200)return -1;
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            try(InputStream in=conn.getInputStream()){
                byte[] buf=new byte[8192];
                int n,total=0;
                while((n=in.read(buf))!=-1){
                    total+=n;
                    if(total>4*1024*1024)break;
                    out.write(buf,0,n);
                }
            }
            JSONObject body=new JSONObject(new String(out.toByteArray(),StandardCharsets.UTF_8));
            if(!body.has("connections"))return -1;
            if(body.isNull("connections"))return 0;
            JSONArray conns=body.optJSONArray("connections");
            return conns!=null?conns.length():-1;
        }catch(Exception ignored){
            return -1;
        }finally{
            if(conn!=null)try{conn.disconnect();}catch(Exception ignored){}
        }
    }

    static int clashConnections() {
        int port=9090;
        String secret="";
        try{
            File cfg=RUNTIME.isFile()?RUNTIME:active("clash");
            if(cfg.isFile()){
                try(BufferedReader reader=new BufferedReader(new InputStreamReader(new FileInputStream(cfg),StandardCharsets.UTF_8))){
                    String line;
                    boolean gotCtrl=false,gotSecret=false;
                    for(int n=0;n<200&&(line=reader.readLine())!=null;n++){
                        if(!gotCtrl&&line.startsWith("external-controller:")){
                            String s=stripYamlScalar(line.substring("external-controller:".length()));
                            int idx=s.lastIndexOf(':');
                            if(idx>=0){
                                int parsed=Integer.parseInt(s.substring(idx+1).trim());
                                if(parsed>=1&&parsed<=65535)port=parsed;
                            }
                            gotCtrl=true;
                        }else if(!gotSecret&&line.startsWith("secret:")){
                            secret=stripYamlScalar(line.substring("secret:".length()));
                            gotSecret=true;
                        }
                        if(gotCtrl&&gotSecret)break;
                    }
                }
            }
        }catch(Exception ignored){}
        return queryClashConnections(port,secret);
    }

    private static String stripYamlScalar(String raw) {
        String s=raw.trim();
        if(s.length()>=2&&((s.startsWith("'")&&s.endsWith("'"))||(s.startsWith("\"")&&s.endsWith("\""))))
            return s.substring(1,s.length()-1).trim();
        int comment=s.indexOf(" #");
        return (comment>=0?s.substring(0,comment):s).trim();
    }

    static JSONObject coreTelemetry(boolean alive,String core) throws JSONException {
        JSONObject out=new JSONObject().put("connections",-1).put("recent_errors",0).put("last_error","");
        if(!alive||!"clash".equals(core))return out;
        try{
            out.put("connections",clashConnections());
        }catch(Exception ignored){}
        try{
            String tail=readTail(file("run/clash.log"),16384);
            int errors=0;
            String lastLine="";
            for(String line:tail.split("\r?\n")){
                if(line.contains("level=error")){
                    errors++;
                    lastLine=line;
                }
            }
            out.put("recent_errors",errors);
            if(!lastLine.isEmpty())out.put("last_error",extractLogMessage(lastLine));
        }catch(Exception ignored){}
        return out;
    }

    static String ctwapSummary(JSONObject dns) throws JSONException {
        JSONArray current=dns.getJSONArray("current");
        if(current.length()>0){
            List<String> values=new ArrayList<>();
            for(int i=0;i<current.length();i++)values.add(current.getString(i));
            return "当前 ctwap 系统 DNS："+String.join("、",values)+"。";
        }
        switch(dns.optString("state")){
            case "missing":return "当前 ctwap 没有系统 DNS。可到「网络 → ctwap DNS」检查补配条件。";
            case "no_network":return "手机尚未联网。";
            case "not_ctwap":return "当前默认网络不是 ctwap。";
            default:return "Android 未返回当前网络的 DNS 状态。";
        }
    }

    static JSONObject diagnostics() throws Exception {
        boolean alive=running();
        String c=setting("bin_name","clash");
        Result health=script("box.iptables","check");
        JSONObject out=healthFields(alive,health).put("core",c)
            .put("network_check",safe(health.text))
            .put("module_enabled",moduleEnabled()).put("scheduler",json(file("run/scheduler/status.json"))).put("jobs",listJobs(10))
            .put("core_telemetry",coreTelemetry(alive,c));
        for(String[] cmd:new String[][]{{"ip","rule"},{"ip","route"},{"ip","link"}}){
            try{Result r=exec(10,cmd);out.put(String.join(" ",cmd),safe(r.text));}catch(Exception ignored){}
        }
        return out;
    }

    static JSONObject logView(String name) throws Exception {
        String output="";
        if(name.equals("maintenance")){
            JSONArray jobs=listJobs(60);
            for(int i=0;i<jobs.length();i++){
                JSONObject job=jobs.getJSONObject(i);
                if(job.has("log")){output=job.getString("log");break;}
            }
        }else{
            if(!LOG_FILES.contains(name))
                throw new Failure("INPUT","不支持的日志");
            output=read(file("run/"+name));
        }
        output=safe(output);
        return new JSONObject().put("text",output.substring(Math.max(0,output.length()-30000)));
    }

    static JSONObject clearLog(String name) throws Exception {
        if(!LOG_FILES.contains(name))throw new Failure("INPUT","不支持清空该日志");
        File target=file("run/"+name);
        if(Files.isSymbolicLink(target.toPath())||Files.isDirectory(target.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS))
            throw new Failure("INPUT","不支持清空该日志");
        if(target.isFile()){
            try(FileOutputStream out=new FileOutputStream(target,false)){
                out.getFD().sync();
            }
        }
        return new JSONObject().put("cleared",true).put("name",name);
    }
    static JSONObject backup() throws Exception {JSONObject files=new JSONObject();for(String name:Arrays.asList("settings.ini","subscriptions.json","profiles.json","package.list.cfg","ap.list.cfg","gid.list.cfg","ctwap-dns.conf"))files.put(name,read(file(name)));for(String c:CORES)files.put(c+"/"+configName(c),read(active(c)));File[] saved=file("profiles/saved").listFiles((d,n)->n.matches("b_[a-f0-9]{32}\\.json"));if(saved!=null)for(File f:saved)files.put("profiles/saved/"+f.getName(),read(f));return new JSONObject().put("format","box-manager-v1").put("created",System.currentTimeMillis()).put("files",files).put("contains_subscription_urls",true);}
    static String restoredSettings(String source) throws Exception {
        // Restore values into the installed script, never execute/import backup code.
        Set<String> keys=new HashSet<>(BOOLS);keys.addAll(STRINGS);keys.add("wifi_ssids_list");
        String result=read(file("settings.ini"));String selectedCore=setting("bin_name","clash");
        Matcher engine=Pattern.compile("(?m)^\\s*bin_name\\s*=\\s*(.*)$").matcher(source);
        if(engine.find()){List<String> values=shellWords(engine.group(1));if(values.size()!=1)throw new Failure("INPUT","备份中的内核设置不是合法数据");selectedCore=core(values.get(0));}
        for(String key:keys){Matcher field=Pattern.compile("(?m)^\\s*"+Pattern.quote(key)+"\\s*=\\s*(.*)$").matcher(source);if(!field.find())continue;List<String> words=shellWords(field.group(1));String value;
            if(key.equals("wifi_ssids_list")){StringBuilder list=new StringBuilder("(");for(String word:words){if(word.length()>64||word.contains("\n"))throw new Failure("INPUT","备份 SSID 列表不合法");list.append(shellQuote(word)).append(' ');}value=list.append(')').toString();}
            else{if(words.size()!=1)throw new Failure("INPUT","备份中的设置不是合法数据："+key);String word=words.get(0);if(BOOLS.contains(key)){if(!word.equals("true")&&!word.equals("false"))throw new Failure("INPUT","备份开关不合法："+key);value=word;}else{validateSetting(key,word,selectedCore);value=shellQuote(word);}}
            String line=key+"="+value;Matcher old=Pattern.compile("(?m)^\\s*"+Pattern.quote(key)+"\\s*=.*$").matcher(result);result=old.find()?old.replaceAll(Matcher.quoteReplacement(line)):result+"\n"+line+"\n";
        }return result;
    }
    static JSONObject restore(JSONObject in) throws Exception {if(running())throw new Failure("RUNNING","请先停止服务，再恢复备份");if(!in.optString("format").equals("box-manager-v1"))throw new Failure("INPUT","不是 Box 管理器备份");JSONObject data=in.getJSONObject("files");Set<String> allowed=new HashSet<>(Arrays.asList("settings.ini","subscriptions.json","profiles.json","package.list.cfg","ap.list.cfg","gid.list.cfg","ctwap-dns.conf"));for(String c:CORES)allowed.add(c+"/"+configName(c));for(Iterator<String> it=data.keys();it.hasNext();){String name=it.next();if(!allowed.contains(name)&&!name.matches("profiles/saved/b_[a-f0-9]{32}\\.json"))throw new Failure("INPUT","备份包含不允许的路径");}data.put("settings.ini",restoredSettings(data.getString("settings.ini")));if(data.has("ctwap-dns.conf")){String dns=data.getString("ctwap-dns.conf").trim();if(!dns.isEmpty()){String[] fields=dns.split(" +",2);data.put("ctwap-dns.conf",ctwapAddresses(fields[0],fields.length==2?fields[1]:"")+"\n");}}JSONObject restoredSubs=new JSONObject(data.getString("subscriptions.json"));JSONArray a=restoredSubs.getJSONArray("sources");for(int i=0;i<a.length();i++){JSONObject source=a.getJSONObject(i);validId(source.getString("id"));validUrl(source.getString("url"));core(source.getString("core"));source.remove("cache");source.put("state","new");}JSONObject restoredProfile=new JSONObject(data.getString("profiles.json"));restoredProfile.put("pending",new JSONObject()).put("network_pending",true);
        try(Guard g=new Guard("configuration",true)){guardIdle();File check=file("run/restore-settings.ini");atomic(check,data.getString("settings.ini"),0600);require(exec(10,SHELL,"-n",check.getPath()),"备份设置语法错误");check.delete();JSONObject before=backup();try{for(Iterator<String> it=data.keys();it.hasNext();){String name=it.next();atomic(file(name),data.getString(name),name.endsWith(".json")?0600:0644);}save(SUBS,restoredSubs);save(PROFILES,restoredProfile);}catch(Exception e){JSONObject old=before.getJSONObject("files");for(Iterator<String> it=old.keys();it.hasNext();){String name=it.next();atomic(file(name),old.getString(name),0644);}throw e;}return new JSONObject().put("restored",true).put("message","备份已恢复；订阅缓存需要重新更新，服务未启动");}
    }
}
