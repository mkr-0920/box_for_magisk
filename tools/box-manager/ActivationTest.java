import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Host-side checks for activation state, legacy cleanup, and layered network probes. */
public final class ActivationTest {
    public static void main(String[] args) throws Exception {
        if(System.getenv("BOX_ROOT")==null||!BoxManager.ROOT.mkdir())
            throw new IllegalArgumentException("BOX_ROOT must point to a new test directory");
        File config=BoxManager.active("clash");
        expect("missing_core",BoxActivation.readiness(false,config));
        expect("missing_config",BoxActivation.readiness(true,config));
        write(config,"\ufeff# template\n---\n{} # empty\n");
        expect("missing_config",BoxActivation.readiness(true,config));
        write(config,"port: 7890\n");
        expect("ready",BoxActivation.readiness(true,config));

        String state="boot-a 29367 clash tun false meta 2022 0 3005 9797 9898 198.18.0.1/16 enable";
        expect("tun",BoxActivation.appliedMode(state,"boot-a","29367"));
        expect(null,BoxActivation.appliedMode(state,"boot-b","29367"));
        expect(null,BoxActivation.appliedMode(state,"boot-a","29368"));
        expect(null,BoxActivation.appliedMode("boot-a 29367 clash tun","boot-a","29367"));

        JSONObject current=BoxActivation.configurationIdentity(config,"当前订阅","boot-a","29367");
        expect("当前订阅",BoxActivation.appliedSource(current,config,"boot-a","29367"));
        expect(JSONObject.NULL,BoxActivation.appliedSource(current,config,"boot-b","29367"));
        expect(JSONObject.NULL,BoxActivation.appliedSource(current,config,"boot-a","29368"));
        expect(false,current.has("content"));
        write(config,"port: 17999\n");
        expect(JSONObject.NULL,BoxActivation.appliedSource(current,config,"boot-a","29367"));

        File verified=BoxManager.file("backup/verified-clash.json");
        File legacy=BoxManager.file("backup/last-good-clash.conf");
        File customBackup=BoxManager.file("backup/my-config.yaml");
        File saved=BoxManager.file("profiles/saved/favorite.json");
        write(verified,"{}");
        write(legacy,"port: 7890\n");
        write(customBackup,"port: 7890\n");
        write(saved,"{}");
        BoxActivation.removeLegacyHistory("","boot-a","29367");
        BoxActivation.removeLegacyHistory("","boot-a","29367");
        expect(false,verified.exists());
        expect(false,legacy.exists());
        expect(true,config.exists());
        expect(true,customBackup.exists());
        expect(true,saved.exists());

        testDnsRace();
        testHttpRaceWithLocalSockets();
        testLayeredProbesAndIndependence();
        System.out.println("Activation identity, legacy cleanup, and layered network probe tests passed");
    }

    private static void testDnsRace() throws Exception {
        String[] hosts={"fail.local","slow.local","fast.local"};
        long start=System.nanoTime();
        JSONObject win=BoxActivation.raceDns(hosts,1500L,host->{
            if("fail.local".equals(host))throw new UnknownHostException(host);
            if("slow.local".equals(host))Thread.sleep(1000L);
        });
        long elapsedMs=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
        expect("ok",win.getString("state"));
        expect(true,win.getString("summary").contains("fast.local"));
        expect(true,elapsedMs<700L);

        JSONObject allFail=BoxActivation.raceDns(hosts,1000L,host->{
            throw new UnknownHostException(host);
        });
        expect("failed",allFail.getString("state"));
        expect(true,allFail.getString("summary").contains("ctwap"));

        JSONObject timedOut=BoxActivation.raceDns(hosts,150L,host->Thread.sleep(1000L));
        expect("unknown",timedOut.getString("state"));
    }

    private static void testHttpRaceWithLocalSockets() throws Exception {
        try(LocalStub ok204=LocalStub.respond("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",0L);
            LocalStub hanging=LocalStub.hang()){
            int closedPort=unusedPort();
            String[] raceUrls={
                "http://127.0.0.1:"+closedPort+"/closed",
                "http://127.0.0.1:"+hanging.port()+"/hang",
                "http://127.0.0.1:"+ok204.port()+"/generate_204"
            };
            long start=System.nanoTime();
            JSONObject won=BoxActivation.raceHttp(raceUrls,2000L,1500,1500,
                "国内","请检查本机网络或直连分流设置。",BoxActivation::httpHeadProbe);
            long elapsedMs=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
            expect("ok",won.getString("state"));
            expect(true,won.getString("summary").contains("HTTP 204"));
            expect(true,won.getString("summary").contains("127.0.0.1"));
            expect(true,elapsedMs<1000L);

            String[] allFailUrls={
                "http://127.0.0.1:"+closedPort+"/a",
                "http://127.0.0.1:"+closedPort+"/b"
            };
            JSONObject failed=BoxActivation.raceHttp(allFailUrls,1500L,1000,1000,
                "海外","可能是当前代理节点异常或延迟过高。",BoxActivation::httpHeadProbe);
            expect("failed",failed.getString("state"));
            expect(true,failed.getString("summary").contains("海外探测站点均未连通"));

            String[] allHangUrls={
                "http://127.0.0.1:"+hanging.port()+"/h1",
                "http://127.0.0.1:"+hanging.port()+"/h2"
            };
            long hangStart=System.nanoTime();
            JSONObject timedOut=BoxActivation.raceHttp(allHangUrls,250L,1500,1500,
                "海外","可能是当前代理节点异常或延迟过高。",BoxActivation::httpHeadProbe);
            long hangElapsedMs=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-hangStart);
            expect("failed",timedOut.getString("state"));
            expect(true,timedOut.getString("summary").contains("超时"));
            expect(true,hangElapsedMs<1000L);
        }
    }

    private static void testLayeredProbesAndIndependence() throws Exception {
        // 1. DNS failure skips domestic, overseas, and connection
        JSONObject dnsFailOut=BoxActivation.runNetworkProbes(
            new JSONObject().put("forwarding",new JSONObject().put("state","ok").put("summary","ok")),
            new String[]{"a.local","b.local"},
            new String[]{"http://127.0.0.1:1/"},
            new String[]{"http://127.0.0.1:1/"},
            500L,500L,300,300,
            host->{throw new UnknownHostException(host);},
            BoxActivation::httpHeadProbe);
        expect("failed",dnsFailOut.getJSONObject("dns").getString("state"));
        expect("skipped",dnsFailOut.getJSONObject("domestic").getString("state"));
        expect("skipped",dnsFailOut.getJSONObject("overseas").getString("state"));
        expect("skipped",dnsFailOut.getJSONObject("connection").getString("state"));

        // 2. DNS timeout skips domestic, overseas, and connection
        JSONObject dnsTimeoutOut=BoxActivation.runNetworkProbes(
            new JSONObject().put("forwarding",new JSONObject().put("state","ok").put("summary","ok")),
            new String[]{"a.local"},
            new String[]{"http://127.0.0.1:1/"},
            new String[]{"http://127.0.0.1:1/"},
            100L,500L,300,300,
            host->Thread.sleep(1000L),
            BoxActivation::httpHeadProbe);
        expect("unknown",dnsTimeoutOut.getJSONObject("dns").getString("state"));
        expect("skipped",dnsTimeoutOut.getJSONObject("domestic").getString("state"));
        expect("skipped",dnsTimeoutOut.getJSONObject("overseas").getString("state"));
        expect("skipped",dnsTimeoutOut.getJSONObject("connection").getString("state"));

        // 3. Both domestic and overseas ok & run concurrently
        try(LocalStub domStub=LocalStub.respond("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",180L);
            LocalStub ovsStub=LocalStub.respond("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",180L)){
            long start=System.nanoTime();
            JSONObject bothOk=BoxActivation.runNetworkProbes(
                new JSONObject().put("forwarding",new JSONObject().put("state","ok").put("summary","ok")),
                new String[]{"ok.local"},
                new String[]{"http://127.0.0.1:"+domStub.port()+"/"},
                new String[]{"http://127.0.0.1:"+ovsStub.port()+"/"},
                500L,1500L,1000,1000,
                host->{},
                BoxActivation::httpHeadProbe);
            long elapsedMs=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
            expect("ok",bothOk.getJSONObject("dns").getString("state"));
            expect("ok",bothOk.getJSONObject("domestic").getString("state"));
            expect("ok",bothOk.getJSONObject("overseas").getString("state"));
            expect("ok",bothOk.getJSONObject("connection").getString("state"));
            expect(true,elapsedMs<340L);

            // 4. Domestic ok, overseas failed -> independent results, connection failed
            int closedPort=unusedPort();
            JSONObject domOnly=BoxActivation.runNetworkProbes(
                new JSONObject(),
                new String[]{"ok.local"},
                new String[]{"http://127.0.0.1:"+domStub.port()+"/"},
                new String[]{"http://127.0.0.1:"+closedPort+"/"},
                500L,1500L,1000,1000,
                host->{},
                BoxActivation::httpHeadProbe);
            expect("ok",domOnly.getJSONObject("domestic").getString("state"));
            expect("failed",domOnly.getJSONObject("overseas").getString("state"));
            expect("failed",domOnly.getJSONObject("connection").getString("state"));

            // 5. Domestic failed, overseas ok -> independent results, connection unknown
            JSONObject ovsOnly=BoxActivation.runNetworkProbes(
                new JSONObject(),
                new String[]{"ok.local"},
                new String[]{"http://127.0.0.1:"+closedPort+"/"},
                new String[]{"http://127.0.0.1:"+ovsStub.port()+"/"},
                500L,1500L,1000,1000,
                host->{},
                BoxActivation::httpHeadProbe);
            expect("failed",ovsOnly.getJSONObject("domestic").getString("state"));
            expect("ok",ovsOnly.getJSONObject("overseas").getString("state"));
            expect("unknown",ovsOnly.getJSONObject("connection").getString("state"));
        }
    }

    private static int unusedPort() throws IOException {
        try(ServerSocket socket=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))){
            return socket.getLocalPort();
        }
    }

    private static final class LocalStub implements AutoCloseable {
        private final ServerSocket server;
        private volatile boolean closed;

        private LocalStub(ServerSocket server,String response,long delayMs,boolean hang) {
            this.server=server;
            Thread acceptor=new Thread(()->{
                while(!closed){
                    try{
                        Socket client=server.accept();
                        Thread worker=new Thread(()->{
                            try(Socket s=client){
                                if(hang){
                                    Thread.sleep(5000L);
                                    return;
                                }
                                if(delayMs>0L)Thread.sleep(delayMs);
                                OutputStream out=s.getOutputStream();
                                out.write(response.getBytes(StandardCharsets.US_ASCII));
                                out.flush();
                            }catch(Exception ignored){}
                        },"test-stub-worker");
                        worker.setDaemon(true);
                        worker.start();
                    }catch(IOException ignored){
                        break;
                    }
                }
            },"test-stub-accept");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        static LocalStub respond(String response,long delayMs) throws IOException {
            return new LocalStub(new ServerSocket(0,16,InetAddress.getByName("127.0.0.1")),response,delayMs,false);
        }

        static LocalStub hang() throws IOException {
            return new LocalStub(new ServerSocket(0,16,InetAddress.getByName("127.0.0.1")),"",0L,true);
        }

        int port() { return server.getLocalPort(); }

        @Override public void close() throws IOException {
            closed=true;
            server.close();
        }
    }

    private static void write(File file,String text) throws Exception {
        file.getParentFile().mkdirs();
        Files.write(file.toPath(),text.getBytes(StandardCharsets.UTF_8));
    }

    private static void expect(Object expected,Object actual) {
        if(!java.util.Objects.equals(expected,actual))throw new AssertionError("Expected "+expected+", got "+actual);
    }
}
