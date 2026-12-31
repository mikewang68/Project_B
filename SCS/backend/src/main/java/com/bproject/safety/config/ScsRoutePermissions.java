package com.bproject.safety.config;

/** The same operation codes are used by the browser and central permission catalog. */
public final class ScsRoutePermissions {
  private ScsRoutePermissions(){}
  public static String required(String method,String path){
    if(!path.startsWith("/api/v1/"))return null;
    String p=path.substring(8);boolean read=method.equals("GET")||method.equals("HEAD");
    if(ScsCentralScope.readOnlyQuery(method,path))return path.equals("/api/v1/rules/conflict-check")?"safety:module:rule:view":"safety:module:ai:model:view";
    if(method.equals("POST")&&p.matches("personnel/[^/]+/(remind|zone-review)"))return "safety:person:detail:execute";
    if(read&&p.matches("safety/dts/(alerts|overlay)"))return "safety:module:alert:view";
    if(read&&p.matches("interlocks/(overview|lines/[GTBC])"))return "safety:module:ops:view";
    if(p.matches("interlock-nodes(?:/.*)?"))return read?"safety:module:ops:view":"safety:module:ops:execute";
    if(p.matches("edge/reconcile/(?:batches(?:/[^/]+)?|simulate)"))return read?"safety:module:ops:view":"safety:module:ops:execute";
    if(read&&p.matches("video/(segments|cameras|live-url|recordings|playback-url)"))return "safety:module:alert:view";
    if(read&&p.matches("review/tasks/[^/]+/(timeline|review-pack)"))return "safety:module:alert:view";
    if(read&&p.equals("ai-assistant/status"))return "safety:module:alert:view";
    if(method.equals("POST")&&p.matches("ai-assistant/alerts/[^/]+/advice"))return "safety:module:alert:view";
    if(method.equals("POST")&&p.matches("ai-assistant/ai-events/[^/]+/advice"))return "safety:module:ai:view";
    if(method.equals("POST")&&p.matches("ai-assistant/tasks/[^/]+/summary"))return "safety:module:alert:view";
    if(read&&p.equals("ops/audit-logs/export"))return "safety:module:ops:export";
    if(read&&p.matches("psms/(active-orders|site-mappings)"))return "safety:home:map:view";
    if(read&&p.matches("psms/work-orders(?:/[^/]+)?/timeline"))return "safety:module:alert:view";
    if(p.startsWith("psms/"))return read?"safety:module:ops:view":"safety:module:ops:execute";
    if(read&&p.matches("wms/(status|verdicts|evidence/(steel-location|silo-metering))"))return "safety:module:ops:view";
    if(method.equals("POST")&&p.matches("mobile/(attachments|hazards|incidents/[^/]+/confirm)"))return "safety:module:alert:handle";
    if(read&&p.matches("shared-dispatch/(plans|work-orders)(/[-_a-zA-Z0-9]{1,128})?"))return "safety:module:rule:view";
    String module;
    if(p.startsWith("ai/models"))module="safety:module:ai:model";
    else if(p.startsWith("ai-events")||p.startsWith("cameras"))module="safety:module:ai";
    else if(p.startsWith("alerts"))module="safety:module:alert";
    else if(p.startsWith("rules"))module="safety:module:rule";
    else if(p.startsWith("ops")||p.startsWith("edge"))module="safety:module:ops";
    else if(p.startsWith("public-data"))module="safety:module:ops";
    else if(p.startsWith("collision"))module="safety:module:collision";
    else if(p.startsWith("analytics"))module="safety:module:stat";
    else if(p.startsWith("fences"))module="safety:fence";
    else if(p.startsWith("personnel")||p.startsWith("persons"))module="safety:person";
    else if(p.startsWith("screen"))module="safety:screen";
    else if(p.startsWith("mobile"))module="safety:mobile";
    else if(read&&(p.startsWith("overview")||p.startsWith("meta/")||p.startsWith("zones")||p.equals("state")))return "safety:home:map:view";
    // 写操作此前落到绑定文件 routes，无条目即 403：非 ADMIN 永远无法使用首页的演示开关
    else if(!read&&p.startsWith("overview"))return "safety:home:map:edit";
    else return null;
    if(p.matches(".*/(export|download)(/.*)?"))return module+":export";
    if(read)return module+switch(module){case "safety:fence"->":list:view";case "safety:person"->":map:view";default->":view";};
    if(module.equals("safety:module:alert"))return module+(p.matches(".*/(review|review-reject)")?":approve":":handle");
    if(module.equals("safety:module:ai:model"))return module+(p.matches(".*/(infer|escalate)")?":execute":":edit");
    if(module.equals("safety:module:ai"))return module+(p.endsWith("/assign")?":assign":":edit");
    if(module.equals("safety:module:rule"))return module+(p.matches(".*/(approve|reject)")?":approve":p.matches(".*/(publish|redeliver|rollback|simulate|simulate-mismatch|conflict-check|conflict-ignore)")?":execute":":edit");
    if(module.equals("safety:person"))return "safety:person:config:edit";
    if(module.equals("safety:fence"))return module+(p.matches(".*/(publish|redeliver)")?":publish":":edit");
    return module+":execute";
  }
}
