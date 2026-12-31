package com.mt.wms.sys;

import com.fasterxml.jackson.databind.*;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import jakarta.annotation.*;

@Component
public class SysClient {
    public record Params(int spanCount,int slotsPerSpan,int alertExpireDays,String source, String lastSuccess) {}
    public record AiRuntime(boolean enabled,String provider,String baseUrl,String model,String apiKey,
            boolean apiKeyConfigured,String apiKeyMasked,String apiKeyLast4,int timeoutSeconds,
            Double temperature,Integer maxTokens,long version,String updatedAt,String effectiveScope,
            String source,String lastSuccess) {}

    private volatile Params current=new Params(13,10,30,"DEFAULT",null);
    private volatile AiRuntime aiRuntime;
    private final Object aiLock=new Object();
    private final AtomicLong aiLastAttemptMs=new AtomicLong(0L);
    private final ObjectMapper json;
    private final String base, token;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    // Keep SYS outages off the WMS request threads and the shared Spring scheduler.
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor();
    public SysClient(ObjectMapper json,@Value("${wms.sys.base-url:}") String base,
                     @Value("${wms.sys.service-token:}") String token) {
        this.json=json; this.base=base.replaceFirst("/+$",""); this.token=token;
    }
    public boolean enabled(){return !base.isBlank() && !token.isBlank();}
    @PostConstruct void start(){
        if(enabled())timer.scheduleWithFixedDelay(this::refresh,0,15,TimeUnit.SECONDS);
    }
    @PreDestroy public void stop(){timer.shutdownNow();}
    public Params params(){return current;}
    public AiRuntime aiRuntime(){return aiRuntime;}

    private String liveSource(){return base.startsWith("http://127.0.0.1:")?"LOCAL":"SYS";}

    private JsonNode call(String path,String body) throws Exception {
        // Strictly send only X-SSO-Service-Token (never Cookie or Authorization) for internal SYS endpoints.
        var b=HttpRequest.newBuilder(URI.create(base+"/api/v1/sys/"+path))
                .header("X-SSO-Service-Token",token).timeout(Duration.ofSeconds(body==null?3:2));
        if(body!=null)b.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        var response=http.send(b.build(),HttpResponse.BodyHandlers.ofString());
        if(response.statusCode()!=200)throw new IllegalStateException("SYS HTTP "+response.statusCode());
        var result=json.readTree(response.body());
        if(!"0".equals(result.path("code").asText()))throw new IllegalStateException("SYS rejected");
        return result.path("data");
    }
    private int positive(JsonNode values,String key,int max){
        int n=Integer.parseInt(values.path(key).asText().trim());
        if(n<1||n>max)throw new IllegalArgumentException(key);
        return n;
    }
    private static String textOr(JsonNode node,String field,String fallback){
        var v=node.path(field);
        if(v.isMissingNode()||v.isNull())return fallback;
        String s=v.asText();
        return s==null?fallback:s.trim();
    }
    void refresh(){
        refreshParams();
        refreshAiRuntime();
    }
    synchronized Params liveLayout(){
        if(enabled())refreshParams();
        return current;
    }
    private synchronized void refreshParams(){
        try {
            var v=call("configs/business-params?projectId=PROJECT_B&subsystemCode=WMS",null).path("values");
            current=new Params(positive(v,"wms.steel.spanCount",99),positive(v,"wms.steel.slotsPerSpan",60),
                    positive(v,"wms.inventory.alertExpireDays",36500),liveSource(),Instant.now().toString());
        } catch(Exception ex){
            var p=current;
            if(p.lastSuccess()!=null)current=new Params(p.spanCount(),p.slotsPerSpan(),p.alertExpireDays(),"CACHE",p.lastSuccess());
            if(ex instanceof InterruptedException)Thread.currentThread().interrupt();
        }
    }
    public void refreshAiRuntimeIfStale(){
        if(!enabled())return;
        long now=System.currentTimeMillis();
        long prev=aiLastAttemptMs.get();
        if(now-prev<2000L)return;
        if(aiLastAttemptMs.compareAndSet(prev,now))refreshAiRuntime();
    }
    public void refreshAiRuntime(){
        if(!enabled())return;
        synchronized(aiLock){
            aiLastAttemptMs.set(System.currentTimeMillis());
            AiRuntime prev=aiRuntime;
            try {
                String path="internal/ai-runtime?projectId=PROJECT_B&regionId=SHEN_TIE&subsystemCode=WMS";
                if(prev!=null&&prev.version()>0)path+="&sinceVersion="+prev.version();
                var d=call(path,null);
                String nowIso=Instant.now().toString();
                if(!d.path("changed").asBoolean(true)&&prev!=null){
                    String updated=textOr(d,"updatedAt",prev.updatedAt());
                    aiRuntime=new AiRuntime(prev.enabled(),prev.provider(),prev.baseUrl(),prev.model(),prev.apiKey(),
                            prev.apiKeyConfigured(),prev.apiKeyMasked(),prev.apiKeyLast4(),prev.timeoutSeconds(),
                            prev.temperature(),prev.maxTokens(),prev.version(),updated,prev.effectiveScope(),
                            liveSource(),nowIso);
                    return;
                }
                boolean en=d.path("enabled").asBoolean(true);
                String provider=textOr(d,"provider","openai-compatible");
                String baseUrl=textOr(d,"baseUrl","").replaceAll("/+$","");
                String model=textOr(d,"model","");
                String apiKey=textOr(d,"apiKey","");
                boolean configured=d.path("apiKeyConfigured").asBoolean(!apiKey.isBlank())&&!apiKey.isBlank();
                String masked=textOr(d,"apiKeyMasked","");
                String last4=textOr(d,"apiKeyLast4","");
                if(last4.isBlank()&&configured&&apiKey.length()>=4)last4=apiKey.substring(apiKey.length()-4);
                int timeoutSec=d.path("timeoutSeconds").isInt()?d.path("timeoutSeconds").asInt()
                        :(d.path("timeoutMs").isNumber()?(int)Math.round(d.path("timeoutMs").asDouble()/1000.0):55);
                timeoutSec=Math.min(60,Math.max(5,timeoutSec));
                Double temperature=d.path("temperature").isNumber()?d.path("temperature").asDouble():null;
                Integer maxTokens=d.path("maxTokens").isInt()?d.path("maxTokens").asInt():null;
                long version=d.path("version").asLong(0L);
                String updatedAt=textOr(d,"updatedAt",null);
                String effectiveScope=textOr(d,"effectiveScope","GLOBAL");
                aiRuntime=new AiRuntime(en,provider,baseUrl,model,configured?apiKey:"",configured,masked,
                        configured?last4:"",timeoutSec,temperature,maxTokens,version,updatedAt,effectiveScope,
                        liveSource(),nowIso);
            } catch(Exception ex){
                if(prev!=null){
                    aiRuntime=new AiRuntime(prev.enabled(),prev.provider(),prev.baseUrl(),prev.model(),prev.apiKey(),
                            prev.apiKeyConfigured(),prev.apiKeyMasked(),prev.apiKeyLast4(),prev.timeoutSeconds(),
                            prev.temperature(),prev.maxTokens(),prev.version(),prev.updatedAt(),prev.effectiveScope(),
                            "CACHE",prev.lastSuccess());
                }
                if(ex instanceof InterruptedException)Thread.currentThread().interrupt();
            }
        }
    }
    boolean send(String payload) throws Exception {
        var d=call("logs/task-events","{\"events\":["+payload+"]}");
        int i=d.path("inserted").asInt(-1),r=d.path("duplicated").asInt(-1);
        return (i==1&&r==0)||(i==0&&r==1);
    }
}
