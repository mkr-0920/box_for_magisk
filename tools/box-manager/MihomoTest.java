import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

/** Host-side tests for the same renderer used on Android. Use an empty BOX_ROOT. */
public class MihomoTest {
    static void expect(boolean ok,String message){
        if(!ok)throw new AssertionError(message);
    }
    static File write(String path,String text) throws Exception {
        File f=BoxManager.file(path);
        f.getParentFile().mkdirs();
        Files.write(f.toPath(),text.getBytes(StandardCharsets.UTF_8));
        return f;
    }
    public static void main(String[] args) throws Exception {
        if(System.getenv("BOX_ROOT")==null||!BoxManager.ROOT.mkdir())
            throw new IllegalArgumentException("BOX_ROOT must point to a new test directory");
        write("settings.ini","network_mode='tun'\n");
        write("package.list.cfg","mode:blacklist\n# comment\n");
        File packages=write("packages.list","com.example.feed 10765 /data/user/0/com.example.feed\n");
        StringBuilder input=new StringBuilder(
            "defaults: &defaults {device: meta, stack: mixed}\n"+
            "tun:\n  <<: *defaults\n  exclude-package:\n    - com.example.chat\n"+
            "dns:\n  enable: false\n  nameserver: [223.5.5.5]\nrules:\n");
        for(int i=0;i<9000;i++)input.append("  - DOMAIN,host-").append(i).append(".example.org,DIRECT\n");
        input.append("  - MATCH,DIRECT\n");
        String source=input.toString();
        write("clash/config.yaml",source);
        String generated=BoxManager.renderMihomo(source,packages);
        write("clash/.box-runtime.yaml",generated);
        Map<String,Object> config=BoxManager.loadYaml(generated);
        Map<String,Object> tun=BoxManager.section(config,"tun");
        expect(tun.get("exclude-package").equals(Collections.singletonList("com.example.chat")),"multiline package list");
        expect(generated.contains("  device: meta\n")&&generated.contains("  iproute2-table-index: 2022\n"),"shell TUN fields");
        expect(tun.get("enable").equals(true)&&tun.get("stack").equals("mixed"),"merge key and TUN");
        expect(BoxManager.section(config,"dns").get("enable").equals(false),"DNS changed unintentionally");
        expect(generated.length()>262144&&((List<?>)config.get("rules")).size()==9001,"truncated rules");
        String next=BoxManager.subscriptionSource("dns: {enable: true, nameserver: [119.29.29.29]}\nrules: [DIRECT]");
        expect(next.contains("119.29.29.29")&&!next.contains("223.5.5.5"),"stale subscription DNS");
        write("package.list.cfg","mode:whitelist\n0:com.example.feed\n10:com.example.feed\n999:com.example.feed\n");
        Map<String,Object> selected=BoxManager.section(BoxManager.loadYaml(BoxManager.renderMihomo(source,packages)),"tun");
        expect(!selected.containsKey("exclude-package")&&selected.get("include-uid").equals(Arrays.asList(10765,1010765,99910765)),"cross-user selection");
        expect(source.equals(BoxManager.read(BoxManager.active("clash"))),"source changed");
        for(String filter:Arrays.asList("mode:whitelist","mode:whitelist\n0:com.not.installed")){
            try{
                BoxManager.filterTun(tun,filter,packages);
                throw new AssertionError("unresolved whitelist accepted");
            }catch(BoxManager.Failure expected){expect(expected.code.equals("CONFIG"),"unexpected failure");}
        }
        System.out.println("Mihomo renderer OK: "+generated.length()+" characters; 9001 rules");
    }
}
