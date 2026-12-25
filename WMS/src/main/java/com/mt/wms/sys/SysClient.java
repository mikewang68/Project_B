package com.mt.wms.sys;

import com.fasterxml.jackson.databind.*;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import jakarta.annotation.*;

@Component
public class SysClient {
    public record Params(int spanCount,int slotsPerSpan,int alertExpireDays,String source, String lastSuccess) {}
    private volatile Params current=new Params(13,10,30,"DEFAULT",null);
    private final ObjectMapper json;
    private final String base, token;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    // Keep SYS outages off the WMS request threads and the shared Spring scheduler.
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor();
    public SysClient(ObjectMapper json,@Value("${wms.sys.base-url:}") String base,
                     @Value("${wms.sys.service-token:}") String token) {
        this.json=json; this.base=base.replaceFirst("/+$",""); this.token=token;
    }
    boolean enabled(){return !base.isBlank() && !token.isBlank();}
    @PostConstruct void start(){
        if(enabled())timer.scheduleWithFixedDelay(this::refresh,0,15,TimeUnit.SECONDS);
    }
    @PreDestroy void stop(){timer.shutdownNow();}
    public Params params(){return current;}

    private JsonNode call(String path,String body) throws Exception {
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
    void refresh(){
        try {
            var v=call("configs/business-params?projectId=PROJECT_B&subsystemCode=WMS",null).path("values");
            current=new Params(positive(v,"wms.steel.spanCount",99),positive(v,"wms.steel.slotsPerSpan",60),
                    positive(v,"wms.inventory.alertExpireDays",36500),base.startsWith("http://127.0.0.1:")?"LOCAL":"SYS",Instant.now().toString());
        } catch(Exception ex){
            var p=current;
            if(p.lastSuccess()!=null)current=new Params(p.spanCount(),p.slotsPerSpan(),p.alertExpireDays(),"CACHE",p.lastSuccess());
            if(ex instanceof InterruptedException)Thread.currentThread().interrupt();
        }
    }
    boolean send(String payload) throws Exception {
        var d=call("logs/task-events","{\"events\":["+payload+"]}");
        int i=d.path("inserted").asInt(-1),r=d.path("duplicated").asInt(-1);
        return (i==1&&r==0)||(i==0&&r==1);
    }
}
