import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** Subscription labels are display data, never file names or download targets. */
final class SubscriptionName {
    private static final Pattern FILE=Pattern.compile(
        "(?i)(?:^|;)\\s*(filename\\*?)\\s*=\\s*(?:\"([^\"]*)\"|([^;]*))");
    private static final Pattern NAMED_PATH=Pattern.compile(
        "(?i)/(?:download/(?:collection/)?|api/file/|file/)([^/]+)/?$");

    static String clean(String text) {
        if(text==null)return "";
        String name=text.replaceAll("[\\p{Cc}\\u202A-\\u202E\\u2066-\\u2069]"," ").trim()
            .replaceAll("\\s+"," ").replaceFirst("(?i)\\.(yaml|yml|json|txt)$","").trim();
        if(name.isEmpty()||name.contains("\uFFFD")||name.matches("(?i).*(://|[?&]|token=|password=|secret=).*")
                ||name.matches("(?i)config|clash|mihomo|subscribe|subscription|sub|download|sing-box|default|\\.+")
                ||name.matches("[a-zA-Z0-9_=-]{28,}"))return "";
        return name.length()<=80?name:name.substring(0,Character.isHighSurrogate(name.charAt(79))?79:80);
    }

    private static String decode(String value,String charset) {
        try{return URLDecoder.decode(value.replace("+","%2B"),charset);}
        catch(Exception malformed){return "";}
    }

    static String title(String value) {
        if(value==null||value.length()>4096)return "";
        value=value.trim();
        if(value.regionMatches(true,0,"base64:",0,7)){
            String data=value.substring(7).trim().replace('-','+').replace('_','/');
            try{return clean(new String(Base64.getDecoder().decode(data),StandardCharsets.UTF_8));}
            catch(IllegalArgumentException malformed){return "";}
        }
        return clean(value.matches(".*%[0-9a-fA-F]{2}.*")?decode(value,"UTF-8"):value);
    }

    static String filename(String header) {
        if(header==null||header.length()>4096)return "";
        Matcher matcher=FILE.matcher(header);
        String fallback="";
        while(matcher.find()){
            String value=(matcher.group(2)!=null?matcher.group(2):matcher.group(3)).trim();
            boolean extended=matcher.group(1).endsWith("*");
            String charset="UTF-8";
            if(extended){
                String[] parts=value.split("'",3);
                if(parts.length==3){
                    charset=parts[0];
                    if(!charset.equalsIgnoreCase("UTF-8")&&!charset.equalsIgnoreCase("ISO-8859-1"))continue;
                    value=parts[2];
                }
            }
            value=decode(value,charset);
            String name=clean(value.substring(Math.max(value.lastIndexOf('/'),value.lastIndexOf('\\'))+1));
            if(extended&&!name.isEmpty())return name;
            if(!extended)fallback=name;
        }
        return fallback;
    }

    static String detect(URL original,String headerName,Map<String,Object> config) {
        String name=title(original.getRef());
        if(name.isEmpty()&&!headerName.equalsIgnoreCase(original.getHost()))name=headerName;
        for(String key:new String[]{"profile-title","profile-name","name","title"}){
            if(name.isEmpty()&&config.get(key) instanceof String)name=title((String)config.get(key));
        }
        if(name.isEmpty()){
            Matcher path=NAMED_PATH.matcher(original.getPath());
            if(path.find())name=clean(decode(path.group(1),"UTF-8"));
        }
        return name.equalsIgnoreCase(original.getHost())?"":name;
    }

    static boolean automatic(JSONObject source) {
        if(source.has("auto_name"))return source.optBoolean("auto_name");
        // Earlier one-click imports recorded only the hostname.
        try{return source.optString("name").equalsIgnoreCase(new URL(source.optString("url")).getHost());}
        catch(Exception invalid){return false;}
    }

    static String unique(String detected,JSONArray sources,String id) throws Exception {
        String base=detected.isEmpty()?"我的订阅":detected;
        for(int i=1;;i++){
            String suffix=i==1?"":" ("+i+")";
            int end=Math.min(80-suffix.length(),base.length());
            if(Character.isHighSurrogate(base.charAt(end-1)))end--;
            String candidate=base.substring(0,end)+suffix;
            boolean used=false;
            for(int j=0;j<sources.length();j++){
                JSONObject other=sources.getJSONObject(j);
                if(!other.optString("id").equals(id)&&candidate.equalsIgnoreCase(other.optString("name"))){
                    used=true;
                    break;
                }
            }
            if(!used)return candidate;
        }
    }
}
