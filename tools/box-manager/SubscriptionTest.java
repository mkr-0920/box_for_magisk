import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

/** Host regression: only candidates that can really be launched are pending. */
public final class SubscriptionTest {
    static void expect(boolean ok,String message){
        if(!ok)throw new AssertionError(message);
    }
    static File write(String path,String value) throws Exception {
        File file=BoxManager.file(path);
        file.getParentFile().mkdirs();
        Files.write(file.toPath(),value.getBytes(StandardCharsets.UTF_8));
        return file.getCanonicalFile();
    }
    static JSONObject source(String kind,String state) throws Exception {
        String id=BoxManager.id();
        File cache=write("clash/subscription/box-cache/"+id+".json","{}");
        return new JSONObject().put("id",id).put("core","clash").put("kind",kind)
            .put("enabled",true).put("cache",cache.getPath()).put("state",state);
    }
    static void state(JSONObject db,JSONObject profile,JSONObject source,String expected) throws Exception {
        JSONObject view=BoxManager.subscriptions(new JSONObject(db.toString()),new JSONObject(profile.toString()));
        String actual=BoxManager.find(view,source.getString("id")).getString("state");
        expect(actual.equals(expected),expected+" != "+actual);
    }
    static void rejectedPreview(Map<String,Object> data,String core,String requested,String code) throws Exception {
        try{
            BoxManager.identifySubscription(data,core,requested);
            throw new AssertionError("Unexpected preview");
        }catch(BoxManager.Failure failure){
            expect(failure.code.equals(code),failure.code+" != "+code);
        }
    }
    static void previewTypes() throws Exception {
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("proxies",Collections.singletonList(Collections.singletonMap("name","node")));
        expect(BoxManager.identifySubscription(data,"clash","").equals("nodes"),"Mihomo node list");
        data.put("description","unrecognized metadata");
        rejectedPreview(data,"clash","","SUBSCRIPTION_TYPE_REQUIRED");
        expect(BoxManager.identifySubscription(data,"clash","nodes").equals("nodes"),"explicit node list");
        data.put("rules","not a list");
        rejectedPreview(data,"clash","nodes","FORMAT");
        rejectedPreview(data,"clash","","FORMAT");
        data.put("rules",Collections.singletonList("MATCH,DIRECT"));
        expect(BoxManager.identifySubscription(data,"clash","").equals("full"),"full Mihomo configuration");
        data.clear();
        data.put("outbounds",Collections.singletonList(Collections.singletonMap("type","direct")));
        expect(BoxManager.identifySubscription(data,"sing-box","").equals("full"),"full sing-box configuration");
        rejectedPreview(Collections.singletonMap("error","login required"),"clash","full","FORMAT");
    }

    static void cleanupLifecycle() throws Exception {
        long now=System.currentTimeMillis();
        JSONObject source=source("nodes","cached");
        String dir=BoxManager.cacheDir("clash")+"/", prefix=source.getString("id")+"-";
        File original=write(dir+prefix+BoxManager.id()+".json","proxies: []\n");
        File replacement=write(dir+prefix+BoxManager.id()+".json","proxies: [new]\n");
        File duplicate=write(dir+prefix+BoxManager.id()+".json","proxies: [new]\n");
        File unknown=write(dir+"unmanaged.json","{}");
        source.put("cache",replacement.getPath());
        JSONArray sources=new JSONArray().put(source);
        write("subscriptions.json",new JSONObject().put("sources",sources).toString());
        expect(BoxManager.matchingCache("clash",duplicate,source,sources).equals(replacement),"identical refresh would publish a duplicate");
        expect(BoxManager.matchingCache("clash",original,source,sources).equals(original),"identical old provider not reusable");

        String provider="proxy-providers: {box: {path: "+original.getPath().replace('\\','/')+"}}\n";
        write("clash/.box-runtime.yaml",provider);
        String preview=BoxManager.id(),fetch=BoxManager.id(),missed=BoxManager.id();
        File previewCache=write(dir+"preview-"+preview+".json","{}");
        File previewConfig=write("run/pending/preview-"+preview+".json","{}");
        File pending=write("run/pending/clash-"+BoxManager.id()+".json","{}");
        File discarded=write("run/pending/clash-"+BoxManager.id()+".json","{}");
        File stale=write("run/pending/preview-"+missed+".json","{}");
        write("profiles.json",new JSONObject().put("pending",new JSONObject()
            .put("clash",new JSONObject().put("path",pending.getPath()))).toString());
        write("run/jobs/"+preview+".json",new JSONObject().put("type","subscription-preview").put("state","success")
            .put("preview",new JSONObject().put("expires_at",now+1000)).toString());
        File inFlight=write(dir+".download-"+fetch+"-"+source.getString("id")+".tmp","incomplete");
        write("run/jobs/"+fetch+".json","{\"state\":\"running\"}");
        BoxManager.cleanupManagedFiles(now);
        expect(original.isFile()&&replacement.isFile(),"active runtime or subscribed cache deleted");
        expect(previewCache.isFile()&&previewConfig.isFile()&&pending.isFile(),"usable draft deleted");
        expect(inFlight.isFile()&&unknown.isFile(),"download or unmanaged file deleted");
        expect(!duplicate.exists()&&!discarded.exists()&&!stale.exists(),"obsolete versions were kept");

        write("clash/.box-runtime.yaml","{}");
        write("run/preparing.json","{}");
        write("run/preparing.prev",provider);
        BoxManager.cleanupManagedFiles(now+2000);
        expect(original.isFile(),"failed-start transaction no longer has its old provider");
        expect(!previewCache.exists()&&!previewConfig.exists(),"expired preview was retained");
        Files.delete(BoxManager.file("run/preparing.json").toPath());
        File saved=write("profiles/saved/"+BoxManager.id()+".json",new JSONObject().put("content",provider).toString());
        BoxManager.cleanupManagedFiles(now+2000);
        expect(original.isFile(),"user-saved profile dependency deleted");
        Files.delete(saved.toPath());
        BoxManager.cleanupManagedFiles(now+2000);
        expect(!original.exists()&&replacement.isFile(),"applied version did not release the obsoleted cache");
    }
    static void names() throws Exception {
        java.net.URL link=new java.net.URL("https://example.org/download/collection/%E5%AE%B6%E7%94%A8?token=private");
        Map<String,Object> config=new LinkedHashMap<>();
        expect("家用".equals(SubscriptionName.detect(link,"",config)),"Sub-Store name");
        config.put("name","配置标题");
        expect("配置标题".equals(SubscriptionName.detect(link,"",config)),"profile metadata");
        String encoded=java.util.Base64.getEncoder().encodeToString("测试 🚀".getBytes(StandardCharsets.UTF_8));
        String title=SubscriptionName.title("base64:"+encoded);
        expect("测试 🚀".equals(SubscriptionName.detect(link,title,config)),"base64 profile title");
        expect("自定义".equals(SubscriptionName.detect(new java.net.URL(link+"#自定义"),title,config)),"user fragment");
        expect("机场 A+B".equals(SubscriptionName.filename("attachment; filename=\"fallback.yaml\"; filename*=UTF-8''%E6%9C%BA%E5%9C%BA%20A+B.yaml")),"encoded filename");
        expect("Example".equals(SubscriptionName.filename("attachment; filename=\"Example.yaml\"")),"quoted filename");
        expect(SubscriptionName.title("base64:%%%!").isEmpty(),"invalid title");
        expect(SubscriptionName.detect(new java.net.URL("https://example.org/api/v1/client/subscribe?token=private"),"",Collections.emptyMap()).isEmpty(),"do not use token");
        JSONObject old=new JSONObject().put("url",link.toString()).put("name","example.org").put("id","old");
        expect(SubscriptionName.automatic(old),"legacy hostname");
        old.put("name","自定义");
        expect(!SubscriptionName.automatic(old),"manual name");
        expect("自定义 (2)".equals(SubscriptionName.unique("自定义",new JSONArray().put(old),"other")),"duplicate titles");
    }
    public static void main(String[] args) throws Exception {
        names();
        if(System.getenv("BOX_ROOT")==null||!BoxManager.ROOT.mkdir())
            throw new IllegalArgumentException("Use a new BOX_ROOT test directory");
        JSONObject old=source("full","pending"),current=source("full","applied");
        JSONArray sources=new JSONArray().put(old).put(current);
        JSONObject db=new JSONObject().put("sources",sources);
        JSONObject pending=new JSONObject(),selected=new JSONObject().put("clash",current.getString("id"));
        JSONObject profile=new JSONObject().put("pending",pending).put("active_full",selected);

        // Two enabled full subscriptions, one stale pending flag and no pending file.
        state(db,profile,old,"cached");
        state(db,profile,current,"applied");
        expect(!BoxManager.participates("clash",selected.getString("clash"),old),"alternate triggered staging");
        expect(BoxManager.participates("clash",selected.getString("clash"),current),"current ignored");
        File file=write("run/pending/example.json","{}");
        JSONObject entry=new JSONObject().put("source",current.getString("id")).put("path",file.getPath());
        pending.put("clash",entry);
        state(db,profile,current,"pending");
        current.put("enabled",false);
        expect(BoxManager.pendingEntry("clash",profile,db)==null,"disabled candidate");
        current.put("enabled",true);
        BoxManager.select(profile,"clash",old.getString("id"));
        expect(!pending.has("clash"),"old full configuration retained");
        pending.put("clash",new JSONObject().put("source","local").put("path",file.getPath()));
        BoxManager.select(profile,"clash","");
        expect(pending.has("clash"),"local edit lost");
        state(db,profile,old,"cached");

        JSONObject first=source("nodes","cached"),second=source("nodes","cached"),failed=source("nodes","failed");
        JSONArray existingNodes=new JSONArray().put(first);
        expect(BoxManager.hasEnabledSource(existingNodes,"clash"),"adding a full source would switch away from nodes");
        expect(!BoxManager.hasEnabledSource(existingNodes,"sing-box"),"other core affected selection");
        sources.put(first).put(second).put(failed);
        write("run/pending/example.json","proxy-providers:\n  box_"+first.getString("id")+": {}\n");
        entry=new JSONObject().put("source","nodes").put("path",file.getPath());
        pending.put("clash",entry);
        state(db,profile,first,"pending");
        state(db,profile,second,"cached");
        expect(BoxManager.pendingEntry("clash",profile,db)!=null,"legacy node candidate ignored");
        JSONObject members=new JSONObject();
        for(JSONObject item:new JSONObject[]{first,second,failed})members.put(item.getString("id"),item.getString("cache"));
        entry.put("members",members);
        state(db,profile,second,"pending");
        state(db,profile,failed,"pending");
        BoxManager.markCommitted("clash",entry,false,sources);
        pending.remove("clash");
        state(db,profile,current,"cached");
        state(db,profile,first,"prepared");
        BoxManager.markCommitted("clash",null,true,sources);
        state(db,profile,second,"applied");
        state(db,profile,failed,"applied");
        expect(failed.getBoolean("update_failed"),"lost the error from the last fetch when applying cached data");
        pending.put("clash",entry);
        BoxManager.invalidateSource(profile,second);
        expect(!pending.has("clash"),"deleted node still in candidate");
        pending.put("clash",entry);
        Files.delete(file.toPath());
        expect(BoxManager.pendingEntry("clash",profile,db)==null,"missing candidate is pending");
        previewTypes();
        String basis=BoxManager.previewBasis("clash",db,profile.toString());
        db.put("schedule",new JSONObject().put("next_at",3600));
        expect(basis.equals(BoxManager.previewBasis("clash",db,profile.toString())),"schedule changed preview");
        first.put("cache",file.getPath());
        expect(!basis.equals(BoxManager.previewBasis("clash",db,profile.toString())),"stale node-cache basis accepted");
        basis=BoxManager.previewBasis("clash",db,profile.toString());
        write("package.list.cfg","mode:whitelist\n");
        expect(!basis.equals(BoxManager.previewBasis("clash",db,profile.toString())),"stale filter basis accepted");
        JSONObject job=new JSONObject().put("id",BoxManager.id()).put("core","clash")
            .put("input",new JSONObject().put("url","https://example.com/feed"));
        expect(!BoxManager.previewSource(job,"standby","nodes",file,false).getBoolean("enabled"),"standby merged automatically");
        expect(BoxManager.previewSource(job,"active","nodes",file,true).getBoolean("enabled"),"chosen nodes not enabled");
        cleanupLifecycle();
        System.out.println("Subscription status, preview classification, confirmation basis and commit checks passed");
    }
}
