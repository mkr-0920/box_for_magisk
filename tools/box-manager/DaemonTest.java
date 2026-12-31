import java.io.*;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Host-side protocol and offline routing regressions. No system daemon or device needed. */
public final class DaemonTest {
    static void expect(boolean ok,String message){
        if(!ok)throw new AssertionError(message);
    }
    static byte[] request(String action) throws Exception {
        JSONObject input=new JSONObject().put("action",action);
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        BoxDaemon.write(out,new JSONObject().put("op","service").put("input",input),131072);
        return out.toByteArray();
    }
    static JSONObject exchange(byte[] request,BoxDaemon.Handler handler) throws Exception {
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        BoxDaemon.serveOne(new ByteArrayInputStream(request),out,handler);
        return BoxDaemon.read(new ByteArrayInputStream(out.toByteArray()),131072);
    }
    static void rejected(String op,JSONObject input,String code) throws Exception {
        try{
            BoxDaemon.execute(op,input);
            throw new AssertionError("Unexpected success: "+op);
        }catch(BoxManager.Failure failure){expect(failure.code.equals(code),failure.code);}
    }
    static Process workerFixture(String mode) throws IOException {
        boolean windows=System.getProperty("os.name").startsWith("Windows");
        String java=new File(System.getProperty("java.home"),windows?"bin/java.exe":"bin/java").getPath();
        return new ProcessBuilder(java,"-cp",System.getProperty("java.class.path"),DaemonTest.class.getName(),mode)
            .redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }
    static void workerReaping() throws Exception {
        Process finished=workerFixture("finished"),active=workerFixture("ordinary-output");
        try{
            List<BoxDaemon.Worker> children=new ArrayList<>(Arrays.asList(new BoxDaemon.Worker(finished),new BoxDaemon.Worker(active)));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(finished.getInputStream().available()==0||active.getInputStream().available()==0){
                expect(System.nanoTime()<deadline,"worker fixtures did not start");
                Thread.sleep(20);
            }
            long now=System.nanoTime();
            BoxDaemon.reapWorkers(children,now);
            expect(finished.isAlive()&&active.isAlive(),"worker exit grace was not respected");
            BoxDaemon.reapWorkers(children,now+TimeUnit.SECONDS.toNanos(1));
            expect(finished.waitFor(5,TimeUnit.SECONDS),"completed worker was not reaped");
            expect(active.isAlive(),"worker without a completion signal was killed");
            BoxDaemon.reapWorkers(children,now+TimeUnit.SECONDS.toNanos(2));
            expect(children.size()==1&&children.get(0).process==active,"active worker must keep the daemon draining");
        }finally{
            finished.destroyForcibly();
            active.destroyForcibly();
            finished.waitFor(5,TimeUnit.SECONDS);
            active.waitFor(5,TimeUnit.SECONDS);
        }
    }
    public static void main(String[] args) throws Exception {
        if(args.length==1){
            System.out.write(args[0].equals("finished")?BoxDaemon.WORKER_COMPLETE:'{');
            System.out.flush();
            Thread.sleep(60000);
            return;
        }
        if(System.getenv("BOX_ROOT")==null||System.getenv("BOX_MODULE")==null||!BoxManager.ROOT.mkdir()||!BoxManager.MODULE.mkdir())
            throw new IllegalArgumentException("BOX_ROOT and BOX_MODULE must be new test directories");
        BoxDaemon.verifyPeer(0);
        BoxManager.Result busy=new BoxManager.Result(75,"BOX_XTABLES_BUSY: iptables lock busy");
        JSONObject health=BoxManager.healthFields(true,busy);
        expect(health.getBoolean("running")&&!health.getBoolean("healthy")&&health.getBoolean("check_busy"),"busy check");
        expect(!BoxManager.checkBusy(new BoxManager.Result(75,"not a lock")),"unexpected exit 75");
        expect(!BoxManager.checkBusy(new BoxManager.Result(4,busy.text)),"unclassified exit 4");
        expect(!BoxManager.healthFields(false,null).getBoolean("check_busy"),"stopped proxy");
        expect(BoxDaemon.forwardingDisabled(new BoxManager.Result(1,"IPv4 forwarding is disabled.")),"ipv4 forwarding disabled");
        expect(BoxDaemon.forwardingDisabled(new BoxManager.Result(1,"IPv6 forwarding is disabled.")),"ipv6 forwarding disabled");
        expect(!BoxDaemon.forwardingDisabled(new BoxManager.Result(0,"OK: clash PID 42")),"healthy check");
        expect(!BoxDaemon.forwardingDisabled(new BoxManager.Result(1,"Missing tun IPv4 rules.")),"missing rules");
        expect(!BoxDaemon.forwardingDisabled(busy),"busy check not forwarding");
        expect(!BoxDaemon.forwardingDisabled(null),"null check");
        try{BoxDaemon.verifyPeer(10000);throw new AssertionError("App peer accepted");}
        catch(BoxManager.Failure expected){expect(expected.code.equals("DAEMON_PEER"),"peer identity");}
        List<String> actions=new ArrayList<>();
        BoxDaemon.Handler handle=(op,input)->{
            expect(op.equals("service"),"wrong operation");
            String action=input.getString("action");
            actions.add(action);
            if(action.equals("restart"))throw new BoxManager.Failure("SERVICE","重启失败");
            return input;
        };
        byte[] valid=request("start");
        for(byte[] invalid:new byte[][]{{0,0,0,1},{-1,-1,-1,-1},{0,2,0,1},Arrays.copyOf(valid,valid.length-1)})
            expect(!exchange(invalid,handle).getBoolean("ok"),"malformed frame");
        expect(actions.isEmpty(),"incomplete command was applied");
        expect(exchange(valid,handle).getJSONObject("data").getString("action").equals("start"),"success response");
        expect(exchange(request("restart"),handle).getJSONObject("error").getString("code").equals("SERVICE"),"lost error code");
        try{
            BoxDaemon.serveOne(new ByteArrayInputStream(request("stop")),new OutputStream(){
                public void write(int b) throws IOException{throw new IOException("client disconnected");}
            },handle);
            throw new AssertionError("missing disconnect");
        }catch(IOException disconnected){expect(actions.equals(Arrays.asList("start","restart","stop")),"lost or replayed command");}
        JSONObject start=new JSONObject().put("action","start");
        rejected("service",start,"DAEMON_OFFLINE");
        rejected("network-change",new JSONObject(),"DAEMON_OFFLINE");
        rejected("prepare",new JSONObject(),"INPUT");
        expect(!BoxDaemon.requiresDaemon("service",new JSONObject().put("action","stop")),"offline stop unavailable");
        Files.createFile(BoxManager.file("settings.ini").toPath());
        Files.createDirectories(BoxManager.file("run/requests").toPath());
        Files.createFile(BoxManager.file("run/manager-suspended.json").toPath());
        rejected("config.save",new JSONObject(),"BUSY");
        expect(!BoxManager.SUBS.exists(),"upgrade initialized missing metadata");
        BoxDaemon.route("resume",new JSONObject());
        Files.createFile(new File(BoxManager.MODULE,"disable").toPath());
        Files.write(BoxManager.SUBS.toPath(),"{}".getBytes(StandardCharsets.UTF_8));
        Files.write(BoxManager.PROFILES.toPath(),"{}".getBytes(StandardCharsets.UTF_8));
        rejected("service",new JSONObject().put("action","recover"),"UNSUPPORTED");
        rejected("service",new JSONObject().put("action","rollback"),"UNSUPPORTED");
        rejected("config.delete",new JSONObject(),"DISABLED");
        rejected("config.discard",new JSONObject(),"DISABLED");
        String id=BoxManager.id();
        File part=BoxManager.file("run/requests/"+id);
        Files.write(part.toPath(),Base64.getEncoder().encode(start.toString().getBytes(StandardCharsets.UTF_8)));
        rejected("request.finish",new JSONObject().put("id",id).put("operation","service"),"DISABLED");
        expect(!part.exists(),"chunk was not consumed");
        expect(BoxDaemon.route("subscriptions",new JSONObject()).getBoolean("ok"),"disabled reads unavailable");
        // Verify logs.clear offline availability and strict whitelist.
        expect(!BoxDaemon.requiresDaemon("logs.clear",new JSONObject()),"logs.clear should not require daemon");
        for(String bad:new String[]{"maintenance","","../settings.ini","daemon/status.json","unknown.log"})
            rejected("logs.clear",new JSONObject().put("name",bad),"INPUT");
        File runsLog=BoxManager.file("run/runs.log");
        Files.write(runsLog.toPath(),"old log line\n".getBytes(StandardCharsets.UTF_8));
        JSONObject cleared=BoxDaemon.execute("logs.clear",new JSONObject().put("name","runs.log"));
        expect(cleared.getBoolean("cleared")&&"runs.log".equals(cleared.getString("name")),"runs.log clear response");
        expect(runsLog.length()==0,"runs.log was not truncated");
        JSONObject missingCleared=BoxDaemon.execute("logs.clear",new JSONObject().put("name","clash.log"));
        expect(missingCleared.getBoolean("cleared")&&"clash.log".equals(missingCleared.getString("name")),"missing log clear response");
        // Verify daemon log time formatting.
        expect(BoxDaemon.formatLogTime(1700000000000L).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"),"daemon log timestamp format");
        // Verify use_module_on_ctwap_only config default and readback.
        expect(!BoxManager.config().getBoolean("use_module_on_ctwap_only"),"use_module_on_ctwap_only default false");
        Files.write(BoxManager.file("settings.ini").toPath(),"use_module_on_ctwap_only=true\n".getBytes(StandardCharsets.UTF_8));
        expect(BoxManager.config().getBoolean("use_module_on_ctwap_only"),"use_module_on_ctwap_only read true");
        // Verify ctwapStatus transport/extra inference and networkSummary degradation.
        JSONObject wifiDns=BoxManager.ctwapStatus(new BoxManager.Result(0,"state=not_ctwap\nreason=wifi\nnetwork=\ncurrent=\npreferred=223.5.5.5\ntransport=wifi\nextra=\n"));
        JSONObject wifiSummary=BoxManager.networkSummary(wifiDns);
        expect("wifi".equals(wifiSummary.getString("type"))&&!wifiSummary.getBoolean("is_ctwap"),"wifi network summary");
        JSONObject inferredCtwap=BoxManager.ctwapStatus(new BoxManager.Result(0,"state=managed\nreason=ready\nnetwork=boot:10:rmnet0\ncurrent=223.5.5.5\npreferred=223.5.5.5 119.29.29.29\n"));
        JSONObject ctwapSummary=BoxManager.networkSummary(inferredCtwap);
        expect("mobile".equals(ctwapSummary.getString("type"))&&"ctwap".equals(ctwapSummary.getString("extra"))&&ctwapSummary.getBoolean("is_ctwap"),"inferred ctwap summary");
        JSONObject noNet=BoxManager.ctwapStatus(new BoxManager.Result(0,"state=no_network\nreason=offline\nnetwork=\ncurrent=\npreferred=223.5.5.5\n"));
        expect("none".equals(BoxManager.networkSummary(noNet).getString("type")),"inferred no_network summary");
        expect("unavailable".equals(BoxManager.networkSummary().getString("ctwap_state")),"missing script network summary fallback");
        // Verify coreTelemetry gating and log parsing.
        JSONObject idleTelemetry=BoxManager.coreTelemetry(false,"clash");
        expect(idleTelemetry.getInt("connections")==-1&&idleTelemetry.getInt("recent_errors")==0&&idleTelemetry.getString("last_error").isEmpty(),"stopped telemetry");
        expect(BoxManager.coreTelemetry(true,"sing-box").getInt("connections")==-1,"non-clash telemetry");
        File clashLog=BoxManager.file("run/clash.log");
        Files.write(clashLog.toPath(),"time=\"2026-12-28T18:00:00Z\" level=info msg=\"started\"\ntime=\"2026-12-28T18:01:00Z\" level=error msg=\"fetch https://example.com/sub?token=abc failed\"\n".getBytes(StandardCharsets.UTF_8));
        JSONObject clashTelemetry=BoxManager.coreTelemetry(true,"clash");
        expect(clashTelemetry.getInt("recent_errors")==1&&clashTelemetry.getString("last_error").contains("[订阅地址]")&&!clashTelemetry.getString("last_error").contains("example.com"),"clash log telemetry sanitization");
        workerReaping();
        System.out.println("Box daemon protocol, disconnect, lifecycle gates and worker reaping passed");
    }
}
