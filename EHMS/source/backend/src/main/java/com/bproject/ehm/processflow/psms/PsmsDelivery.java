package com.bproject.ehm.processflow.psms;

import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import static com.bproject.ehm.processflow.psms.PsmsContract.*;

/** Explicitly invoked after the fault/review transaction. No background privilege or shared push by default. */
@Service @Profile("server")
@ConditionalOnProperty(name="ehm.psms.enabled",havingValue="true")
public class PsmsDelivery {
    private final OpenGaussJsonStore db;
    private final Environment env;
    private final ObjectMapper mapper;
    public PsmsDelivery(OpenGaussJsonStore db,Environment env,ObjectMapper mapper){
        this.db=db;this.env=env;this.mapper=mapper;
    }
    @Transactional
    public Delivery send(String eventId){
        if(eventId==null||!eventId.matches("[FR]-[a-zA-Z0-9][a-zA-Z0-9._:-]{0,79}"))throw new IllegalArgumentException();
        db.lockAggregate(PsmsExchange.OUT,eventId);
        var message=db.find(PsmsExchange.OUT,eventId,Message.class).orElseThrow(PsmsAvailability::missing);
        var last=db.find("psms-delivery",eventId,Delivery.class).orElse(new Delivery(eventId,0,"DISABLED",null,false));
        if(last.acknowledged()||!env.getProperty("ehm.psms.push",Boolean.class,false))return last;
        if(env.acceptsProfiles(org.springframework.core.env.Profiles.of("simulation-local"))
                ||"EHMS_DEMO".equals(message.areaCode())||message.assetCode().matches("^(CAT-|SAMPLE-|MQ-SIM-|SIM-DEMO-).*"))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"模拟业务不允许外发");
        int limit=env.getProperty("ehm.psms.max-attempts",Integer.class,3);
        if(last.attempts()>=limit)return last;
        String result;
        try{result=post(message);}
        catch(HttpTimeoutException e){result="TIMEOUT";}
        catch(InterruptedException e){Thread.currentThread().interrupt();result="INTERRUPTED";}
        catch(java.io.IOException e){result="IO_ERROR";}
        boolean ok="RECEIVED".equals(result);
        var attempt=new Delivery(eventId,last.attempts()+1,ok||last.attempts()+1<limit?result:"ESCALATE_"+result,
                Instant.now(),ok);
        db.save("psms-attempt",eventId+"/"+attempt.attempts(),attempt);
        return db.save("psms-delivery",eventId,attempt);
    }
    String post(Message message)throws java.io.IOException,InterruptedException{
        var token=env.getProperty("ehm.psms.outbound-token","");
        String dest=env.getProperty("ehm.psms."+("review".equals(message.kind())?"review-url":"fault-url"),"");
        int ms=env.getProperty("ehm.psms.timeout-ms",Integer.class,2000);
        URI uri=URI.create(dest);
        if(token.isBlank()||!"https".equals(uri.getScheme())||uri.getHost()==null||uri.getUserInfo()!=null
                ||uri.getQuery()!=null||uri.getFragment()!=null||ms<1||ms>30000)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"尚未配置获批的工艺接收服务");
        var timeout=Duration.ofMillis(ms);
        var request=HttpRequest.newBuilder(uri).timeout(timeout)
                .header("Content-Type","application/json").header("Authorization","Bearer "+token)
                .header("X-Project-Id",env.getRequiredProperty("ehm.psms.project"))
                .header("Idempotency-Key","EHMS:"+message.eventId())
                .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(message))).build();
        var response=HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER)
                .build().send(request,HttpResponse.BodyHandlers.ofByteArray());
        if(response.statusCode()/100!=2)return "HTTP_"+response.statusCode();
        var ack=mapper.readTree(response.body());
        return ack!=null&&message.eventId().equals(ack.path("eventId").asText())
                &&"RECEIVED".equals(ack.path("status").asText())?"RECEIVED":"NO_ACK";
    }
}
