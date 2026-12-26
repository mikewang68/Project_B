package com.bproject.ehm.processflow.psms;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.bproject.ehm.processflow.application.ProcessCheck;
import java.time.Instant;
import java.math.BigDecimal;
import java.util.*;

public final class PsmsContract {
    private PsmsContract(){}
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Signal(Boolean value,String quality,String reason,String source,
                         Instant collectedAt,Instant validUntil,String evidenceRef){}
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Availability(String assetCode,String areaCode,String componentCode,Boolean online,
            Boolean fault,Boolean occupied,Boolean maintenance,String source,Instant collectedAt,
            Instant validUntil,String quality,String evidenceRef,Map<String,Signal> signals,
            List<String> restrictiveOrders,boolean advisoryOnly){}
    public record Performance(String areaCode,String eventId,String taskId,ProcessCheck.Node node,
            String assetCode,String siloCode,Instant startedAt,Instant endedAt,BigDecimal quantity,
            String unit,String evidenceRef){
        String device(){return assetCode!=null?assetCode:siloCode;}
        Performance withNormalizedQuantity(){
            return new Performance(areaCode,eventId,taskId,node,assetCode,siloCode,startedAt,endedAt,
                    quantity.stripTrailingZeros(),unit,evidenceRef);
        }
    }
    public record Receipt(String receiptId,String eventId,String taskId,Instant receivedAt,String status){}
    record Actual(Performance performance,Receipt receipt){}
    public record Reading(String areaCode,String assetCode,String componentCode,String field,Boolean value,
            String source,Instant collectedAt,Instant validUntil,String evidenceRef,
            com.bproject.ehm.processflow.ports.ProcessPeerPorts.Quality quality,Boolean simulated){}
    public record Fault(String areaCode,String faultId,String performanceEventId){}
    public record Review(String areaCode,String eventId,String performanceEventId,String checkId){}
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Message(String source,String kind,String eventId,String areaCode,String taskId,
            String performanceEventId,String receiptId,String node,String assetCode,String componentCode,
            String faultId,String level,String matching,String workOrderNo,String conclusion,
            Instant occurredAt,Instant validUntil,List<String> evidenceRefs,boolean advisoryOnly){}
    public record Send(String areaCode,String eventId){}
    public record Delivery(String eventId,int attempts,String result,Instant attemptedAt,boolean acknowledged){}
    public record TestResult(String retestId,String pointCode,Instant testedAt,boolean passed){}
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Recheck(Message faultNotice,String workOrderNo,String orderStatus,List<String> completedScope,
            List<TestResult> retests,String conclusion,Instant reviewedAt,String authorizationRef,
            Instant validUntil,String quality,boolean advisoryOnly){}
    static String id(String value){
        if(value==null||!value.matches("[a-zA-Z0-9][a-zA-Z0-9._:-]{0,79}"))throw new IllegalArgumentException();
        return value;
    }
}
