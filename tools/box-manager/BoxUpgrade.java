import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import org.json.JSONObject;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Installer-only recovery for an older daemon waiting on a finished subscription job. */
public final class BoxUpgrade {
    private static final File PROC=new File("/proc");
    private static final String PROCESS="/system/bin/app_process";

    public static void main(String[] args) {
        try{
            System.exit(reapLegacyWorkers()?0:1);
        }catch(Exception uncertain){
            // No raw worker output or paths in the module installer UI.
            System.exit(1);
        }
    }

    static boolean reapLegacyWorkers() throws Exception {
        if(!BoxManager.ROOT.getCanonicalPath().equals("/data/adb/box"))return false;
        try(BoxManager.Guard control=new BoxManager.Guard("daemon-control",false);
                BoxManager.Guard worker=new BoxManager.Guard("worker",false);
                BoxManager.Guard configuration=new BoxManager.Guard("configuration",false);
                BoxManager.Guard metadata=new BoxManager.Guard("metadata",false)){
            if(!upgradePaused(PROC,new File(BoxManager.ROOT,"run")))return false;
            int pid=BoxManager.json(BoxManager.file("run/daemon/status.json")).optInt("daemon_pid");
            File daemon=pidDirectory(PROC,pid);
            if(!arguments(daemon,PROCESS,"/system/bin","BoxManager","daemon-run")
                    ||!oldClassPath(daemon)||!ownsDaemonLock(daemon,pid))return false;
            String started=processStart(daemon);
            List<Integer> children=children(daemon);
            List<String> identities=new ArrayList<>();
            for(int child:children){
                File proc=pidDirectory(PROC,child);
                String identity=processStart(proc);
                if(!finishedWorker(proc,pid,BoxManager.file("run/jobs"))||!oldClassPath(proc)
                        ||!children(proc).isEmpty())return false;
                identities.add(identity);
            }
            if(children.isEmpty()||!started.equals(processStart(daemon))||!ownsDaemonLock(daemon,pid)
                    ||!upgradePaused(PROC,new File(BoxManager.ROOT,"run")))return false;
            // Old writers acquire one of the locks held above, even after
            // recording the final job result. No pending writes may begin here.
            for(int i=0;i<children.size();i++){
                int child=children.get(i);
                File proc=pidDirectory(PROC,child);
                if(!proc.exists())continue;
                if(!finishedWorker(proc,pid,BoxManager.file("run/jobs"))
                        ||!oldClassPath(proc)||!identities.get(i).equals(processStart(proc)))return false;
                try{Os.kill(child,OsConstants.SIGKILL);}
                catch(ErrnoException gone){if(gone.errno!=OsConstants.ESRCH)throw gone;}
            }
        }
        // Never just assume signal delivery released the daemon lock.
        for(int i=0;i<20;i++){
            try(BoxManager.Guard daemon=new BoxManager.Guard("daemon",false)){return true;}
            catch(BoxManager.Failure busy){Thread.sleep(100);}
        }
        return false;
    }

    static boolean upgradePaused(File proc,File run) throws Exception {
        JSONObject marker=BoxManager.json(new File(run,"manager-suspended.json"));
        if(marker.has("protocol")||!"module-upgrade".equals(marker.optString("reason")))return false;
        String sockets=BoxManager.read(new File(proc,"net/unix"));
        return sockets.startsWith("Num")&&!sockets.contains("@box_for_root.manager.v1");
    }

    private static File pidDirectory(File proc,int pid) throws IOException {
        if(pid<=1)throw new IOException("Invalid process ID");
        return new File(proc,Integer.toString(pid));
    }

    private static String processStart(File process) throws IOException {
        String stat=BoxManager.read(new File(process,"stat"));
        int end=stat.lastIndexOf(')');
        if(end<0)throw new IOException("Missing process status");
        String[] fields=stat.substring(end+1).trim().split("\\s+");
        if(fields.length<=19||!fields[19].matches("[0-9]+"))throw new IOException("Missing start time");
        return fields[19];
    }

    private static boolean arguments(File process,String... expected) throws IOException {
        String[] argv=BoxManager.read(new File(process,"cmdline")).split("\\x00");
        return Arrays.equals(argv,expected);
    }

    private static boolean oldClassPath(File process) throws IOException {
        String[] env=BoxManager.read(new File(process,"environ")).split("\\x00");
        return Arrays.asList(env).contains("CLASSPATH=/data/adb/box/tools/box-manager.dex");
    }

    static boolean finishedWorker(File process,int parent,File jobs) throws Exception {
        String[] stat=BoxManager.read(new File(process,"status")).split("\\n");
        boolean ours=false,root=false;
        for(String s:stat){
            if(s.startsWith("PPid:"))ours=s.substring(5).trim().equals(Integer.toString(parent));
            if(s.startsWith("Uid:"))root=s.substring(4).trim().matches("0\\s+0\\s+0\\s+0");
        }
        if(!ours||!root)return false;
        String[] argv=BoxManager.read(new File(process,"cmdline")).split("\\x00");
        if(argv.length!=5||!argv[4].matches("b_[a-f0-9]{32}")
                ||!Arrays.equals(argv,new String[]{PROCESS,"/system/bin","BoxManager","worker",argv[4]}))
            return false;
        JSONObject job=BoxManager.json(new File(jobs,argv[4]+".json"));
        String type=job.optString("type");
        return argv[4].equals(job.optString("id"))&&"done".equals(job.optString("stage"))
            &&Arrays.asList("subscription","subscription-preview","subscription-add").contains(type)
            &&Arrays.asList("success","failed","partial","cancelled").contains(job.optString("state"));
    }

    private static boolean ownsDaemonLock(File process,int pid) throws Exception {
        File[] fds=new File(process,"fd").listFiles();
        if(fds==null)return false;
        String lock=BoxManager.file("run/daemon.lock").getCanonicalPath();
        for(File fd:fds){
            String target;
            try{target=Files.readSymbolicLink(fd.toPath()).toString();}
            catch(IOException closed){continue;}
            if(!target.equals(lock))continue;
            for(String line:BoxManager.read(new File(process,"fdinfo/"+fd.getName())).split("\\n"))
                if(line.matches("lock:\\s+[0-9]+:\\s+POSIX\\s+ADVISORY\\s+WRITE\\s+"+pid+"\\s+.*"))return true;
        }
        return false;
    }

    private static List<Integer> children(File process) throws Exception {
        File[] threads=new File(process,"task").listFiles();
        if(threads==null||threads.length==0)throw new IOException("Cannot identify worker processes");
        List<Integer> result=new ArrayList<>();
        for(File thread:threads){
            File entry=new File(thread,"children");
            if(!entry.isFile())throw new IOException("Cannot identify worker processes");
            String ids=new String(BoxManager.bytes(entry),StandardCharsets.UTF_8).trim();
            if(!ids.isEmpty())for(String id:ids.split("\\s+"))result.add(Integer.parseInt(id));
        }
        return result;
    }
}
