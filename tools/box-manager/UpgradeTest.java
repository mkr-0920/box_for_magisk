import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONObject;

public final class UpgradeTest {
    private static final String ID="b_0123456789abcdef0123456789abcdef";

    private static void write(File file,String text) throws Exception {
        file.getParentFile().mkdirs();
        Files.write(file.toPath(),text.getBytes(StandardCharsets.UTF_8));
    }

    private static void check(boolean condition,String message){
        if(!condition)throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        File root=Files.createTempDirectory("box-upgrade-test").toFile();
        File proc=new File(root,"proc"),run=new File(root,"run"),worker=new File(proc,"5438");
        File jobs=new File(run,"jobs"),job=new File(jobs,ID+".json");
        File cmdline=new File(worker,"cmdline"),status=new File(worker,"status");
        String argv=String.join("\0","/system/bin/app_process","/system/bin","BoxManager","worker",ID)+"\0";
        write(cmdline,argv);
        write(status,"PPid:\t13438\nUid:\t0\t0\t0\t0\n");
        JSONObject record=new JSONObject().put("id",ID).put("type","subscription-preview").put("stage","done");
        write(job,record.put("state","success").toString());
        check(BoxUpgrade.finishedWorker(worker,13438,jobs),"completed worker was not recognized");
        check(!BoxUpgrade.finishedWorker(worker,1,jobs),"unrelated daemon accepted");
        write(status,"PPid:\t13438\nUid:\t10000\t10000\t10000\t10000\n");
        check(!BoxUpgrade.finishedWorker(worker,13438,jobs),"non-root worker accepted");
        write(status,"PPid:\t13438\nUid:\t0\t0\t0\t0\n");
        write(job,record.put("state","running").toString());
        check(!BoxUpgrade.finishedWorker(worker,13438,jobs),"active worker accepted");
        write(job,record.put("state","success").put("id",ID+"x").toString());
        check(!BoxUpgrade.finishedWorker(worker,13438,jobs),"wrong task accepted");
        write(job,record.put("id",ID).toString());
        write(cmdline,argv.replace("BoxManager","OtherManager"));
        check(!BoxUpgrade.finishedWorker(worker,13438,jobs),"unrelated process accepted");
        File marker=new File(run,"manager-suspended.json"),sockets=new File(proc,"net/unix");
        write(marker,"{\"reason\":\"module-upgrade\"}");
        write(sockets,"Num RefCount\n");
        check(BoxUpgrade.upgradePaused(proc,run),"paused installation not recognized");
        write(marker,"{\"reason\":\"module-upgrade\",\"protocol\":2}");
        check(!BoxUpgrade.upgradePaused(proc,run),"current daemon accepted by legacy recovery");
        write(marker,"{\"reason\":\"module-upgrade\"}");
        write(sockets,"Num RefCount\n00: @box_for_root.manager.v1\n");
        check(!BoxUpgrade.upgradePaused(proc,run),"daemon with open listener accepted");
        Files.delete(sockets.toPath());
        check(!BoxUpgrade.upgradePaused(proc,run),"unreadable listener state accepted");
        System.out.println("Upgrade guard rejected active and unrelated processes.");
    }
}
