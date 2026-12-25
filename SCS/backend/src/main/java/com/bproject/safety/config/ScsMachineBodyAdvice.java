package com.bproject.safety.config;

import com.fasterxml.jackson.databind.*;
import java.io.*;
import java.lang.reflect.Type;
import java.util.*;
import org.springframework.core.MethodParameter;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;
import org.springframework.web.context.request.*;

/** Validate the entire machine batch before any controller/cache/database side effect. */
@ControllerAdvice
public class ScsMachineBodyAdvice extends RequestBodyAdviceAdapter {
  private final ObjectMapper mapper;private final NamedParameterJdbcTemplate jdbc;
  public ScsMachineBodyAdvice(ObjectMapper mapper,@org.springframework.beans.factory.annotation.Autowired(required=false) NamedParameterJdbcTemplate jdbc){this.mapper=mapper;this.jdbc=jdbc;}
  public boolean supports(MethodParameter p,Type type,Class<? extends HttpMessageConverter<?>> converter){return ScsMachineRegistry.current()!=null;}
  public HttpInputMessage beforeBodyRead(HttpInputMessage input,MethodParameter parameter,Type type,Class<? extends HttpMessageConverter<?>> converter)throws IOException{
    String path=((ServletRequestAttributes)RequestContextHolder.currentRequestAttributes()).getRequest().getRequestURI();
    int maxBytes="/api/v1/edge/reconcile/batches".equals(path)?2*1024*1024:262144;
    byte[] bytes=input.getBody().readNBytes(maxBytes+1);if(bytes.length>maxBytes)throw ScsMachineRegistry.denied();
    JsonNode body;try{body=mapper.readTree(bytes);}catch(Exception e){throw ScsMachineRegistry.denied();}
    var binding=ScsMachineRegistry.current();if(binding==null)throw ScsMachineRegistry.denied();binding.revalidate();
    validate(binding,path,body);
    return new HttpInputMessage(){public InputStream getBody(){return new ByteArrayInputStream(bytes);}public HttpHeaders getHeaders(){return input.getHeaders();}};
  }
  void validate(ScsMachineRegistry.Binding binding,String path,JsonNode body){
    if(jdbc==null||body==null||!body.isObject()||forgedTuple(body))throw ScsMachineRegistry.denied();
    if(body.hasNonNull("source")&&!binding.id().equals(body.path("source").asText()))throw ScsMachineRegistry.denied();
    // AI 视觉事件为扁平单对象（无批数组）：按绑定持有的 CAMERA 对象校验摄像头归属与存在性。
    if("/api/v1/ai-events/ingest".equals(path)){
      JsonNode camera=body.path("cameraCode");
      if(!camera.isTextual()||camera.asText().isBlank())throw ScsMachineRegistry.denied();
      String code=camera.asText().trim();
      if(!binding.owns(ScsCentralScope.Root.CAMERA,code))throw ScsMachineRegistry.denied();
      verifyOwnedRows(binding,ScsCentralScope.Root.CAMERA,Set.of(code));
      return;
    }
    // 断网补传核验批次：校验 items 非空且不超过 5000 条；按绑定持有的 EDGE_NODE（nodeId）或逐条 deviceCode 校验归属与存在性。
    if("/api/v1/edge/reconcile/batches".equals(path)){
      validateReconcileBatch(binding,body);
      return;
    }
    // 六层安全联锁节点批量上报：允许同一设备在同一批内上报多个不同联锁层（按 deviceCode+layer+nodeCode 去重），并校验唯一 deviceCode 归属。
    if("/api/v1/ingest/interlock-node".equals(path)){
      validateInterlockNodeBatch(binding,body);
      return;
    }
    String array,key,prefix="";ScsCentralScope.Root root;
    switch(path){
      case "/api/v1/ingest/person-position"->{array="positions";key="id";root=ScsCentralScope.Root.PERSONNEL;}
      case "/api/v1/ingest/device-state"->{array="devices";key="code";root=ScsCentralScope.Root.COLLISION;}
      case "/api/v1/ingest/radar"->{array="readings";key="pairDevice";root=ScsCentralScope.Root.COLLISION;}
      case "/api/v1/ingest/zone-state"->{array="zones";key="code";root=ScsCentralScope.Root.AREA;}
      case "/api/v1/ingest/uwb-station"->{array="stations";key="stationId";prefix="UWB:";root=ScsCentralScope.Root.RUNTIME;}
      default->throw ScsMachineRegistry.denied();
    }
    var entries=body.path(array);if(!entries.isArray()||entries.isEmpty()||entries.size()>1000)throw ScsMachineRegistry.denied();
    Set<String> ids=new HashSet<>();for(var item:entries){String id=prefix+item.path(key).asText();if(!binding.owns(root,id)||!ids.add(id))throw ScsMachineRegistry.denied();}
    verifyOwnedRows(binding,root,ids);
  }
  private void validateInterlockNodeBatch(ScsMachineRegistry.Binding binding,JsonNode body){
    var entries=body.path("nodes");
    if(!entries.isArray()||entries.isEmpty()||entries.size()>1000)throw ScsMachineRegistry.denied();
    Set<String> deviceIds=new HashSet<>();
    Set<String> nodeKeys=new HashSet<>();
    for(var item:entries){
      if(!item.isObject())throw ScsMachineRegistry.denied();
      String deviceCode=item.path("deviceCode").asText("").trim();
      String rawLayer=item.path("layer").asText("").trim();
      if(deviceCode.isEmpty()||rawLayer.isEmpty()||!binding.owns(ScsCentralScope.Root.COLLISION,deviceCode))throw ScsMachineRegistry.denied();
      var layerDef=com.bproject.safety.module.interlock.SixLayerInterlock.findLayer(rawLayer);
      String layerKey=layerDef!=null?layerDef.code():rawLayer.toUpperCase(Locale.ROOT);
      String explicitNode=item.path("nodeCode").asText("").trim().toUpperCase(Locale.ROOT);
      String uniqueKey=explicitNode.isEmpty()?(deviceCode+"|"+layerKey):(deviceCode+"|"+layerKey+"|"+explicitNode);
      if(!nodeKeys.add(uniqueKey))throw ScsMachineRegistry.denied();
      deviceIds.add(deviceCode);
    }
    verifyOwnedRows(binding,ScsCentralScope.Root.COLLISION,deviceIds);
  }
  private void validateReconcileBatch(ScsMachineRegistry.Binding binding,JsonNode body){
    var items=body.path("items");
    if(!items.isArray()||items.isEmpty()||items.size()>5000)throw ScsMachineRegistry.denied();
    if(binding.objects().containsKey(ScsCentralScope.Root.EDGE_NODE)){
      JsonNode nodeIdNode=body.path("nodeId");
      if(!nodeIdNode.isTextual()||nodeIdNode.asText().isBlank())throw ScsMachineRegistry.denied();
      String nodeId=nodeIdNode.asText().trim();
      if(!binding.owns(ScsCentralScope.Root.EDGE_NODE,nodeId))throw ScsMachineRegistry.denied();
      verifyOwnedRows(binding,ScsCentralScope.Root.EDGE_NODE,Set.of(nodeId));
      return;
    }
    Map<ScsCentralScope.Root,Set<String>> ownedByRoot=new EnumMap<>(ScsCentralScope.Root.class);
    List<ScsCentralScope.Root> candidateRoots=List.of(
        ScsCentralScope.Root.COLLISION,ScsCentralScope.Root.PERSONNEL,ScsCentralScope.Root.CAMERA,
        ScsCentralScope.Root.AREA,ScsCentralScope.Root.RUNTIME);
    for(var item:items){
      if(!item.isObject())throw ScsMachineRegistry.denied();
      JsonNode devNode=item.path("deviceCode");
      if(!devNode.isTextual()||devNode.asText().isBlank())throw ScsMachineRegistry.denied();
      String dev=devNode.asText().trim();
      ScsCentralScope.Root matchedRoot=null;
      String matchedKey=null;
      for(var root:candidateRoots){
        if(binding.owns(root,dev)){matchedRoot=root;matchedKey=dev;break;}
        if(root==ScsCentralScope.Root.RUNTIME&&binding.owns(root,"UWB:"+dev)){matchedRoot=root;matchedKey="UWB:"+dev;break;}
      }
      if(matchedRoot==null)throw ScsMachineRegistry.denied();
      ownedByRoot.computeIfAbsent(matchedRoot,k->new HashSet<>()).add(matchedKey);
    }
    for(var entry:ownedByRoot.entrySet()){
      verifyOwnedRows(binding,entry.getKey(),entry.getValue());
    }
  }
  private void verifyOwnedRows(ScsMachineRegistry.Binding binding,ScsCentralScope.Root root,Set<String> ids){
    if(ids.isEmpty())throw ScsMachineRegistry.denied();
    var scope=binding.scope();
    Long count=jdbc.queryForObject(
        "SELECT count(*) FROM "+ScsDatabaseSchemas.legacyTable(root.table)+" WHERE "+root.key+" IN (:ids) AND project_id=:p AND region_id=:r AND subsystem_code=:s",
        Map.of("ids",ids,"p",scope.projectId(),"r",scope.regionId(),"s",scope.subsystemCode()),Long.class);
    if(count==null||count!=ids.size())throw ScsMachineRegistry.denied();
  }
  private boolean forgedTuple(JsonNode node){
    if(node.isObject()){var fields=node.fields();while(fields.hasNext()){var f=fields.next();if(Set.of("project_id","region_id","subsystem_code","projectId","regionId","subsystemCode","userContext","my_info").contains(f.getKey())||forgedTuple(f.getValue()))return true;}}
    else if(node.isArray())for(var value:node)if(forgedTuple(value))return true;
    return false;
  }
}
