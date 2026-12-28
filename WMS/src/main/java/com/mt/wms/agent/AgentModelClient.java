package com.mt.wms.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mt.wms.sys.SysClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

@Component
class AgentModelClient {
    record RuntimeSnapshot(boolean enabled,String baseUrl,String apiKey,String model,int timeoutSeconds,
            double temperature,int maxTokens,String provider,long version,String updatedAt,String source,
            boolean apiKeyConfigured,String apiKeyLast4) {
        boolean ready() {return enabled&&apiKeyConfigured&&!apiKey.isBlank()&&!baseUrl.isBlank();}
    }

    private final ObjectMapper mapper;
    private final String fallbackBase,fallbackKey,fallbackModel;
    private final boolean fallbackEnabled;
    private final int fallbackTimeout;
    private final SysClient sysClient;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Semaphore slots=new Semaphore(2);
    private final AtomicInteger failures=new AtomicInteger();
    private volatile long retryAfter;
    private volatile long syncedVersion=-1L;

    @Autowired
    AgentModelClient(ObjectMapper mapper,@Value("${wms.agent.base-url}")String base,
            @Value("${wms.agent.api-key}")String key,@Value("${wms.agent.model}")String model,
            @Value("${wms.agent.enabled:true}")boolean enabled,@Value("${wms.agent.timeout-seconds:30}")int timeout,
            @Autowired(required=false) SysClient sysClient) {
        this.mapper=mapper;this.fallbackBase=base.replaceAll("/+$","");this.fallbackKey=key==null?"":key;
        this.fallbackModel=model;this.fallbackEnabled=enabled;this.fallbackTimeout=Math.min(60,Math.max(5,timeout));
        this.sysClient=sysClient;
    }

    AgentModelClient(ObjectMapper mapper,String base,String key,String model,boolean enabled,int timeout) {
        this(mapper,base,key,model,enabled,timeout,null);
    }

    private static String last4Of(String key) {
        return key!=null&&key.length()>=4?key.substring(key.length()-4):null;
    }

    void refreshFromSys() {
        if(sysClient!=null) sysClient.refreshAiRuntimeIfStale();
    }

    RuntimeSnapshot snapshot() {
        if(sysClient!=null&&sysClient.enabled()) {
            SysClient.AiRuntime rt=sysClient.aiRuntime();
            if(rt!=null) {
                if(rt.version()!=syncedVersion) {
                    syncedVersion=rt.version();
                    failures.set(0);
                    retryAfter=0L;
                }
                String resolvedBase=!rt.baseUrl().isBlank()?rt.baseUrl():fallbackBase;
                String resolvedModel=!rt.model().isBlank()?rt.model():fallbackModel;
                int resolvedTimeout=Math.min(60,Math.max(5,rt.timeoutSeconds()>0?rt.timeoutSeconds():fallbackTimeout));
                double resolvedTemp=rt.temperature()!=null&&rt.temperature()>=0.0&&rt.temperature()<=2.0?rt.temperature():0.15;
                int resolvedMaxTokens=rt.maxTokens()!=null&&rt.maxTokens()>=256&&rt.maxTokens()<=4096?rt.maxTokens():1400;
                boolean hasKey=rt.apiKeyConfigured()&&rt.apiKey()!=null&&!rt.apiKey().isBlank();
                String last4=hasKey?(!rt.apiKeyLast4().isBlank()?rt.apiKeyLast4():last4Of(rt.apiKey())):null;
                String provider=rt.provider()!=null&&!rt.provider().isBlank()?rt.provider():"openai-compatible";
                return new RuntimeSnapshot(rt.enabled(),resolvedBase,hasKey?rt.apiKey():"",resolvedModel,
                        resolvedTimeout,resolvedTemp,resolvedMaxTokens,provider,rt.version(),rt.updatedAt(),
                        rt.source(),hasKey,last4);
            }
        }
        boolean hasKey=!fallbackKey.isBlank();
        return new RuntimeSnapshot(fallbackEnabled,fallbackBase,hasKey?fallbackKey:"",fallbackModel,fallbackTimeout,
                0.15,1400,"qwen",1L,null,"ENV",hasKey,hasKey?last4Of(fallbackKey):null);
    }

    String model() {return snapshot().model();}
    String baseUrl() {return snapshot().baseUrl();}
    boolean enabled() {return snapshot().enabled();}
    int timeoutSeconds() {return snapshot().timeoutSeconds();}
    String apiKeyLast4() {return snapshot().apiKeyLast4();}
    boolean configured() {return snapshot().ready();}

    JsonNode completion(List<Map<String,Object>> messages,List<Map<String,Object>> tools) {
        RuntimeSnapshot cfg=snapshot();
        if(!cfg.ready()) throw new IllegalStateException("智能体模型尚未配置或已禁用");
        if(System.currentTimeMillis()<retryAfter) throw new IllegalStateException("模型暂时不可用，稍后可重试；数据库查询仍可使用");
        if(!slots.tryAcquire()) throw new IllegalStateException("模型正在处理其他任务，请稍后重试");
        try {
            Map<String,Object> body=new LinkedHashMap<>();body.put("model",cfg.model());body.put("messages",messages);
            body.put("max_tokens",cfg.maxTokens());body.put("temperature",cfg.temperature());body.put("stream",false);
            if(!tools.isEmpty()) {body.put("tools",tools);body.put("tool_choice","auto");}
            HttpRequest request=HttpRequest.newBuilder(URI.create(cfg.baseUrl()+"/chat/completions"))
                .timeout(Duration.ofSeconds(cfg.timeoutSeconds())).header("Authorization","Bearer "+cfg.apiKey())
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build();
            HttpResponse<String> response=http.send(request,HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()!=200) throw new IllegalStateException("模型接口返回 HTTP "+response.statusCode());
            JsonNode msg=mapper.readTree(response.body()).path("choices").path(0).path("message");
            if(msg.isMissingNode()) throw new IllegalStateException("模型返回格式异常");
            failures.set(0);return msg;
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt();throw new IllegalStateException("模型请求已中断");
        } catch(Exception e) {
            if(failures.incrementAndGet()>=3) retryAfter=System.currentTimeMillis()+60000;
            if(e instanceof IllegalStateException s) throw s;
            // 不暴露请求头、模型返回正文或密钥。
            throw new IllegalStateException("模型连接失败或请求超时，已保留查询结果，可重试");
        } finally {slots.release();}
    }
}
