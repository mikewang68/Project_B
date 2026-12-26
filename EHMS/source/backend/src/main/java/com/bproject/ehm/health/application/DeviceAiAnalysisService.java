package com.bproject.ehm.health.application;

import com.bproject.ehm.alarm.domain.model.Alarm;
import com.bproject.ehm.alarm.domain.model.AlarmStatus;
import com.bproject.ehm.alarm.ports.AlarmRepository;
import com.bproject.ehm.asset.domain.model.Asset;
import com.bproject.ehm.asset.domain.model.DeviceDossier;
import com.bproject.ehm.asset.domain.model.MeasurementPoint;
import com.bproject.ehm.asset.ports.AssetRepository;
import com.bproject.ehm.asset.ports.ComponentRepository;
import com.bproject.ehm.asset.ports.MeasurementPointRepository;
import com.bproject.ehm.assistant.ports.AssistantModelPort;
import com.bproject.ehm.health.domain.model.HealthAssessment;
import com.bproject.ehm.maintenance.domain.model.InspectionTask;
import com.bproject.ehm.maintenance.domain.model.WorkOrder;
import com.bproject.ehm.monitoring.ports.TelemetrySeriesPort;
import com.bproject.ehm.monitoring.ports.TelemetrySeriesPort.TelemetrySample;
import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import com.bproject.ehm.platform.security.EhmCentralScope;
import com.bproject.ehm.platform.security.EhmSsoSessions;
import com.bproject.ehm.platform.security.ProjectContext;
import com.bproject.ehm.shared.error.ResourceNotFoundException;
import com.bproject.ehm.shared.error.ValidationException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.function.Predicate;

/** Advisory read-only evaluation. Does not create a score, approval, work order or machine command. */
@Service
@Profile("server")
public class DeviceAiAnalysisService {
    private static final String MODEL = "deepseek";
    private static final int MAX_POINTS = 8;
    private static final int MAX_HEALTH_POINTS = 24;
    private static final int SAMPLE_LIMIT = 600;
    private static final int EVENT_LIMIT = 200;
    private static final Duration MAX_WINDOW = Duration.ofDays(90);
    private static final Duration BUDGET = Duration.ofSeconds(30);
    private static final Set<String> UNITS = Set.of("A", "mA", "V", "kV", "Hz", "W", "kW", "°C", "℃",
            "mm/s", "mm/s RMS", "m/s²", "m/s2", "r/min", "rpm", "Pa", "kPa", "MPa", "bar", "%", "kg", "t",
            "t/h", "kg/s", "mm", "m", "m/s", "m³/h", "m3/h", "m³/min", "°", "dB", "dB(A)", "s", "h");
    private static final Set<String> CONDITIONS = Set.of("UNKNOWN", "STOPPED", "IDLE", "LOADED", "MAINTENANCE");
    private static final Set<String> RISKS = Set.of("LOW","WATCH","HIGH","UNKNOWN");
    private static final Map<String,String> CHECKS = Map.of(
            "QUALITY", "核对引用测点的校准、安装、采集质量和时钟。",
            "BASELINE", "调取同一设备同工况的历史窗口，核对是否重复出现相同趋势。",
            "CORRELATED", "核对同部件的相关测点和负载，不能从单个参数确认根因。",
            "MAINTENANCE", "核对告警前后的点检、维修和复测记录。",
            "INSPECTION", "请授权维保人员按现场规程检查并补记证据。",
            "LIMITS", "核对所选时段的阈值版本和厂家资料。");
    private static final Map<String,String> GAPS = Map.of(
            "SAMPLES","需要补采有来源和时间戳的参数样本。",
            "BASELINE","缺少同工况基线。",
            "CONDITION","缺少确认的工况或载荷。",
            "BOM","需核实部件或测点映射。",
            "MAINTENANCE","缺少适用的点检、维护或复测材料。",
            "LIMITS","未取得适用阈值或厂家限值。");
    private static final String PROMPT = """
            你是设备健康和故障分析辅助工具，只根据给定的脱敏统计和记录摘要推理；模拟不等于现场。
            使用中文，输出严格 JSON 对象，不要 Markdown：
            {"summary":"观测摘要及限制","risk":"UNKNOWN","findings":[{"title":"候选原因或观测判断",
            "reasoning":"证据支持和局限，每条不超过220字","support":["E1"],"contradict":[]}],
            "checks":["QUALITY"],"missing":["BASELINE"]}
            risk 只允许 LOW、WATCH、HIGH、UNKNOWN，证据不足时 UNKNOWN。findings 最多4条，每条至少引用一个实际支持证据，反对证据可为空。
            只能引用输入已有的 E 编号，登记上下文仅说明资产与测点覆盖、不能证明故障或运行状态。不能把时间窗口当作覆盖率、缺测当作正常或补零。
            checks 只能选 QUALITY、BASELINE、CORRELATED、MAINTENANCE、INSPECTION、LIMITS；missing 只能选 SAMPLES、BASELINE、CONDITION、BOM、MAINTENANCE、LIMITS。
            表达不确定性，不输出健康分、百分比置信度、确定性根因、寿命、作业许可、联锁、停复机或任何控制指令。不能只因告警存在就认定故障。
            """;

    public enum Mode { HEALTH, DIAGNOSIS }
    public record Request(Instant from, Instant to, List<String> pointCodes, String operatingCondition) {}
    public record Coverage(String category,String label,String status,int count,boolean possiblyTruncated) {}
    public record Citation(String evidenceId,String category,String label,String pointCode,Instant from,Instant to,
                           int count,Boolean simulated) {}
    public record Finding(String title,String reasoning,List<String> supportingEvidenceIds,List<String> contradictingEvidenceIds) {}
    public record Report(String summary,String risk,List<Finding> findings,List<String> suggestedChecks,List<String> missingData) {}
    public record Result(Mode mode,String status,String reasonCode,String message,String modelId,String deviceCode,
                         Instant from,Instant to,boolean reviewRequired,List<Coverage> coverage,
                         List<Citation> citations,Report report) {}

    /** Existing native + central view grants gate each evidence category, not only the button's grant. */
    public record Access(boolean assets, boolean components, boolean points, boolean telemetry, boolean alarms,
                         boolean workOrders, boolean inspections, boolean health) {
        public static Access local(){return new Access(true,true,true,true,true,true,true,true);}
        public static Access iam(EhmSsoSessions.Actor actor){
            var c=actor.context();
            java.util.function.BiPredicate<String,String> view=(menu,permission)->
                    c.hasAction("EHMS:"+menu,"VIEW")&&actor.permissions().contains(permission);
            return new Access(view.test("fleet","ehealth:asset:archive:view")||view.test("asset-profile","ehealth:asset:archive:view"),
                    view.test("bom","ehealth:asset:bom:view"),
                    view.test("measurement","ehealth:asset:point:view"),
                    view.test("diagnosis","ehealth:rt:diagnosis:view")||view.test("realtime","ehealth:rt:realtime:view"),
                    view.test("alarm-center","ehealth:alert:center:view"),
                    view.test("workorders","ehealth:maint:order:view"),
                    view.test("inspection","ehealth:maint:check:view"),
                    view.test("health","ehealth:health:score:view"));
        }
    }

    private final AssetRepository assets;
    private final ComponentRepository components;
    private final MeasurementPointRepository points;
    private final TelemetrySeriesPort telemetry;
    private final OpenGaussJsonStore store;
    private final AssistantModelPort models;
    private final ObjectMapper json;
    private final boolean enabled,allowReal;
    private final String defaultProject;
    private final Clock clock;
    private final Semaphore slots = new Semaphore(2);

    @Autowired
    public DeviceAiAnalysisService(AssetRepository assets,ComponentRepository components,MeasurementPointRepository points,
            TelemetrySeriesPort telemetry,OpenGaussJsonStore store,AssistantModelPort models,ObjectMapper json,
            @Value("${ehm.device-ai.enabled:false}") boolean enabled,
            @Value("${ehm.device-ai.allow-real-evidence:false}") boolean allowReal,
            @Value("${ehm.project.default-id:UNASSIGNED}") String defaultProject) {
        this(assets,components,points,telemetry,store,models,json,enabled,allowReal,defaultProject,Clock.systemUTC());
    }

    DeviceAiAnalysisService(AssetRepository assets,ComponentRepository components,MeasurementPointRepository points,
            TelemetrySeriesPort telemetry,OpenGaussJsonStore store,AssistantModelPort models,ObjectMapper json,
            boolean enabled,boolean allowReal,String defaultProject,Clock clock) {
        this.assets=assets;this.components=components;this.points=points;this.telemetry=telemetry;this.store=store;
        this.models=models;this.json=json;this.enabled=enabled;this.allowReal=allowReal;
        this.defaultProject=defaultProject;this.clock=clock;
    }

    public Result health(String deviceCode, Access access){
        var end=clock.instant();
        return analyze(Mode.HEALTH, deviceCode,new Request(end.minus(MAX_WINDOW),end,List.of(),"UNKNOWN"),access);
    }
    public Result diagnosis(String deviceCode, Request input, Access access) {
        if(input==null||input.from()==null||input.to()==null||!input.from().isBefore(input.to())
                ||Duration.between(input.from(),input.to()).compareTo(MAX_WINDOW)>0||input.to().isAfter(clock.instant()))
            throw new ValidationException("请选择已发生的起止时间，跨度最长90天");
        if(input.pointCodes()==null||input.pointCodes().isEmpty()||input.pointCodes().size()>MAX_POINTS)
            throw new ValidationException("请选择1至8个该设备的测点");
        var codes=new LinkedHashSet<String>();
        for(String code:input.pointCodes()){
            var normalized=validCode(code,"测点");
            if(!codes.add(normalized))throw new ValidationException("不能重复选择同一测点");
        }
        String condition=input.operatingCondition()==null||input.operatingCondition().isBlank()?"UNKNOWN":input.operatingCondition();
        if(!CONDITIONS.contains(condition))throw new ValidationException("不支持的工况");
        return analyze(Mode.DIAGNOSIS,deviceCode,new Request(input.from(),input.to(),List.copyOf(codes),condition),access);
    }

    private Result analyze(Mode mode,String deviceCode,Request input,Access access) {
        EhmCentralScope.writeTuple(ProjectContext.require(defaultProject));
        var asset=assets.findByCode(validCode(deviceCode,"设备")).filter(a->!a.archived())
                .orElseThrow(()->new ResourceNotFoundException("当前区域未找到所选活动设备"));
        var result=new Bundle(mode,asset.code(),input);
        if(!slots.tryAcquire())return result.fallback("BUSY","已有分析在处理，请稍后重试。");
        long started=System.nanoTime();
        try{
            List<MeasurementPoint> selected = mode==Mode.DIAGNOSIS
                    ? requestedPoints(asset,input.pointCodes(),access.points()||access.telemetry()) : List.of();
            if(mode==Mode.HEALTH) summarizeInventory(result,asset,access);
            summarizeSeries(result,asset,selected,access,started);
            if(mode==Mode.HEALTH)summarizeEvents(result,asset,access);
            if(result.evidence.isEmpty())return result.fallback("NO_EVIDENCE","没有可用于分析的记录，请核对测点映射、数据质量或补采。");
            if(mode==Mode.DIAGNOSIS&&!result.hasSeries())return result.fallback("NO_EVIDENCE","所选测点没有足够可信的数值证据，请调整时段或补采。");
            if(!enabled)return result.fallback("FEATURE_DISABLED","已读取本地证据，但未启用 DeepSeek。可继续使用规则结果和人工复核。");
            if(result.provenance.size()!=1)return result.fallback("MIXED_PROVENANCE","所选证据混合模拟和非模拟记录，不能混用作模型结论。");
            if(result.provenance.contains(Boolean.FALSE)&&!allowReal)
                return result.fallback("FIELD_EVIDENCE_NOT_APPROVED","未批准将非模拟证据送交 DeepSeek；请使用规则结果或人工复核。");
            var remaining=BUDGET.minusNanos(System.nanoTime()-started);
            if(remaining.isNegative()||remaining.isZero())return result.fallback("TIMEOUT","读取历史已达到分析等待时限，请缩小范围。");
            var selectedModel=models.select(MODEL);
            var status=selectedModel.status();
            if(!status.ready()||!"anonymized".equals(status.dataPolicy()))
                return result.fallback("MODEL_NOT_CONFIGURED","DeepSeek 未就绪或未启用脱敏数据策略，已保留本地证据。");
            Map<String,Object> payload=Map.of("scenario",mode.name(),"windowDays",Duration.between(input.from(),input.to()).toSeconds()/86400.0,
                    "condition",input.operatingCondition(),"simulated",result.provenance.contains(Boolean.TRUE),
                    "coverage",result.coverage.stream().map(c->Map.of("category",c.category(),"status",c.status(),
                            "count",c.count(),"truncated",c.possiblyTruncated())).toList(),"evidence",result.evidence);
            String encoded=json.writeValueAsString(payload);
            var completion=selectedModel.complete(List.of(Map.of("role","system","content",PROMPT),
                    Map.of("role","user","content",encoded)),List.of(),remaining);
            return parse(completion,result);
        }catch(AssistantModelPort.ProviderException e){
            return result.fallback("TIMEOUT".equals(e.code())?"MODEL_TIMEOUT":"MODEL_UNAVAILABLE",
                    "DeepSeek 未返回可用结果，已保留本地证据，可继续人工复核。");
        }catch(com.fasterxml.jackson.core.JsonProcessingException e){
            return result.fallback("FORMAT_ERROR","分析材料格式异常，未提交模型。");
        }catch(ValidationException e){throw e;
        }catch(RuntimeException e){
            return result.fallback("ANALYSIS_UNAVAILABLE","分析服务或数据源暂不可用，请重试或人工复核。");
        }finally{slots.release();}
    }

    private List<MeasurementPoint> requestedPoints(Asset asset,List<String> codes,boolean canView){
        if(!canView)return List.of();
        var indexed=new TreeMap<String,MeasurementPoint>();
        points.findActiveByCodes(codes).stream().filter(p->asset.code().equals(p.assetCode())&&!p.archived())
                .forEach(p->indexed.put(p.code(),p));
        if(indexed.size()!=codes.size()||!indexed.keySet().containsAll(codes))
            throw new ValidationException("至少一个测点不存在，或不属于当前设备和区域");
        return codes.stream().map(indexed::get).toList();
    }

    private void summarizeInventory(Bundle b,Asset asset,Access access){
        if(!access.assets())b.cover("DOSSIER","设备档案","NOT_AUTHORIZED",0,false);
        else try{
            var dossier=store.find("asset-dossier",asset.code(),DeviceDossier.class);
            b.cover("DOSSIER","设备档案","AVAILABLE",dossier.isPresent()?2:1,false);
        }catch(RuntimeException e){b.cover("DOSSIER","设备档案","UNAVAILABLE",0,false);}
        if(!access.components())b.cover("COMPONENTS","部件档案","NOT_AUTHORIZED",0,false);
        else try{
            int n=(int)Math.min(100000,components.countActiveByAssetCode(asset.code()));
            b.cover("COMPONENTS","部件档案",n==0?"EMPTY":"AVAILABLE",n,false);
        }catch(RuntimeException e){b.cover("COMPONENTS","部件档案","UNAVAILABLE",0,false);}
        if(!access.points())b.cover("POINTS","测点定义","NOT_AUTHORIZED",0,false);
        else try{
            int n=(int)Math.min(100000,points.countActiveByAssetCode(asset.code()));
            b.cover("POINTS","测点定义",n==0?"EMPTY":"AVAILABLE",n,false);
        }catch(RuntimeException e){b.cover("POINTS","测点定义","UNAVAILABLE",0,false);}
    }

    private void summarizeSeries(Bundle b,Asset asset,List<MeasurementPoint> picked,Access access,long started){
        if(!access.telemetry()){b.cover("TELEMETRY","测点时序","NOT_AUTHORIZED",0,false);return;}
        var selected=picked;
        int total=selected.size();
        boolean partial=false;
        if(b.mode==Mode.HEALTH)try{
            var codes=points.findEnabledCodesByAssetCode(asset.code()).stream().distinct().sorted().toList();
            total=codes.size();
            partial=total>MAX_HEALTH_POINTS;
            selected=requestedPoints(asset,codes.stream().limit(MAX_HEALTH_POINTS).toList(),true);
        }catch(RuntimeException e){b.cover("TELEMETRY","测点时序","UNAVAILABLE",0,false);return;}
        if(selected.isEmpty()){b.cover("TELEMETRY","测点时序","EMPTY",0,false);return;}
        int accepted=0,queried=0,usable=0,unavailable=0;
        for(var p:selected){
            if(System.nanoTime()-started>BUDGET.minusSeconds(5).toNanos()){
                partial=true;break;
            }
            if(!UNITS.contains(p.unit()))continue;
            queried++;
            try{
                // Public committed telemetry remains the same scoped database source as the monitoring UI.
                var rows=p.code().startsWith("MQ-SIM-")
                        ?store.recent("committed-telemetry","pointCode",p.code(),"sourceTimestamp",b.input.from(),b.input.to(),SAMPLE_LIMIT+1,TelemetrySample.class)
                        :telemetry.history(p.code(),b.input.from(),b.input.to(),SAMPLE_LIMIT+1);
                if(rows.size()>SAMPLE_LIMIT)partial=true;
                int count=series(b,p,rows.stream().limit(SAMPLE_LIMIT).toList(),rows.size()>SAMPLE_LIMIT);
                if(count>0)usable++;
                accepted+=count;
            }catch(RuntimeException e){unavailable++;}
        }
        b.cover("TELEMETRY_POINTS","测点范围 "+queried+" / "+total+" 已查询，"+usable+" 个可用",
                usable==0?"EMPTY":usable<total?"PARTIAL":"AVAILABLE",usable,queried<total);
        b.cover("TELEMETRY","测点时序",accepted==0?(unavailable>0?"UNAVAILABLE":"EMPTY"):
                (partial||usable<total?"PARTIAL":"AVAILABLE"),accepted,partial);
    }

    private int series(Bundle b,MeasurementPoint p,List<TelemetrySample> rows,boolean truncated){
        var values=new TreeMap<Instant,Double>();
        Set<Boolean> provenance=new HashSet<>();
        boolean knownSimulation=p.assetCode().startsWith("SAMPLE-")||p.code().startsWith("MQ-SIM-")
                ||"SYNTHETIC".equals(p.sourceProtocol());
        for(var row:rows){
            if(!p.code().equals(row.pointCode())||!p.assetCode().equals(row.assetCode())||row.simulated()==null
                    ||knownSimulation&&!row.simulated())return 0;
            provenance.add(row.simulated());
            Instant at=row.sourceTimestamp();
            if(!inWindow(at,b.input)||!Objects.equals(row.unit(),p.unit())||row.value()==null||!Double.isFinite(row.value())
                    ||!("GOOD".equals(row.quality())||row.simulated()&&"SYNTHETIC_GOOD".equals(row.quality())))continue;
            var old=values.putIfAbsent(at,row.value());
            if(old!=null&&Double.compare(old,row.value())!=0)return 0;
        }
        if(values.size()<3||provenance.size()!=1)return 0;
        var simulated=provenance.iterator().next();
        var stats=new LinkedHashMap<String,Object>();
        stats.put("metric",metric(p.unit()));
        stats.put("unit",p.unit());stats.put("goodCount",values.size());stats.put("retainedRows",rows.size());
        stats.put("first",values.firstEntry().getValue());stats.put("last",values.lastEntry().getValue());
        stats.put("min",Collections.min(values.values()));stats.put("max",Collections.max(values.values()));
        stats.put("mean",values.values().stream().map(BigDecimal::valueOf).reduce(BigDecimal.ZERO,BigDecimal::add)
                .divide(BigDecimal.valueOf(values.size()),MathContext.DECIMAL64));
        stats.put("spanSeconds",Duration.between(values.firstKey(),values.lastKey()).toSeconds());
        stats.put("possiblyTruncated",truncated);
        if(p.updatedAt()!=null&&!p.updatedAt().isAfter(b.input.from())){
            if(p.lowerLimit()!=null&&Double.isFinite(p.lowerLimit()))stats.put("pointLowerLimit",p.lowerLimit());
            if(p.upperLimit()!=null&&Double.isFinite(p.upperLimit()))stats.put("pointUpperLimit",p.upperLimit());
        }
        b.add("TELEMETRY","测点历史",p.code(),values.firstKey(),values.lastKey(),values.size(),simulated,stats);
        return values.size();
    }

    private void summarizeEvents(Bundle b,Asset asset,Access access){
        String code=asset.code();
        boolean sim=code.startsWith("SAMPLE-")||code.startsWith("MQ-SIM-");
        event(b,access.alarms(),"ALARMS","告警事件","alarm","deviceCode","occurredAt",Alarm.class,code,
                row->code.equals(row.deviceCode())&&inWindow(row.occurredAt(),b.input)&&row.status()!=null
                        &&!Set.of(AlarmStatus.INVALID,AlarmStatus.SUPPRESSED).contains(row.status()),
                row->sim||!"RULE_EVENT".equals(AlarmRepository.categoryOf(row)),
                row->AlarmRepository.categoryOf(row)+"_"+row.status().name(),null);
        event(b,access.workOrders(),"WORK_ORDERS","维修工单","work-order","deviceCode","updatedAt",WorkOrder.class,code,
                row->code.equals(row.deviceCode())&&inWindow(row.updatedAt(),b.input)&&row.status()!=null,
                row->sim,row->row.status().name(),null);
        event(b,access.inspections(),"INSPECTIONS","点检记录","inspection-task","assetCode","submittedAt",InspectionTask.class,code,
                row->code.equals(row.assetCode())&&inWindow(row.submittedAt(),b.input)&&row.status()!=null,
                row->sim,row->row.status().name(),null);
        event(b,access.health(),"HEALTH_HISTORY","已有规则评估","health-assessment","assetCode","generatedAt",HealthAssessment.class,code,
                row->code.equals(row.assetCode())&&inWindow(row.generatedAt(),b.input)&&"COMPLETED".equals(row.status())
                    &&row.healthScore()!=null&&row.healthScore()>=0&&row.healthScore()<=100,
                row->sim,row->"COMPLETED",HealthAssessment::healthScore);
    }

    private <T> void event(Bundle b,boolean permitted,String category,String label,String type,String deviceField,String time,
                           Class<T> cls,String code,Predicate<T> usable,Predicate<T> sim,Function<T,String> classification,
                           Function<T,Integer> score) {
        if(!permitted){b.cover(category,label,"NOT_AUTHORIZED",0,false);return;}
        try{
            var rows=store.recent(type,deviceField,code,time,b.input.from(),b.input.to(),EVENT_LIMIT+1,cls);
            boolean truncated=rows.size()>EVENT_LIMIT;
            var valid=rows.stream().limit(EVENT_LIMIT).filter(usable).toList();
            b.cover(category,label,valid.isEmpty()?"EMPTY":truncated?"PARTIAL":"AVAILABLE",valid.size(),truncated);
            for(boolean simulated:new boolean[]{true,false}){
                var group=valid.stream().filter(r->sim.test(r)==simulated).toList();
                if(group.isEmpty())continue;
                var stats=new LinkedHashMap<String,Object>();
                var counts=new TreeMap<String,Integer>();
                for(var row:group)counts.merge(classification.apply(row),1,Integer::sum);
                stats.put("statusCounts",counts);stats.put("dateSemantics",time);
                if(score!=null){
                    var series=group.stream().map(score).toList();
                    stats.put("existingRuleMin",Collections.min(series));
                    stats.put("existingRuleMax",Collections.max(series));
                    stats.put("existingRuleLatest",series.get(0));
                    stats.put("existingRuleOldest",series.get(series.size()-1));
                }
                b.add(category,label,null,b.input.from(),b.input.to(),group.size(),simulated,stats);
            }
        }catch(RuntimeException e){b.cover(category,label,"UNAVAILABLE",0,false);}
    }

    private Result parse(AssistantModelPort.Completion completion,Bundle b){
        if(completion==null||completion.content()==null||completion.content().length()>9000
                ||(completion.toolCalls()!=null&&!completion.toolCalls().isEmpty()))
            return b.fallback("MODEL_INVALID_OUTPUT","模型未返回可校验的固定格式，结果未采纳。");
        try{
            var node=json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(completion.content());
            requireFields(node,Set.of("summary","risk","findings","checks","missing"));
            String summary=text(node.get("summary"),450);
            String risk=text(node.get("risk"),10);
            if(!RISKS.contains(risk))throw new IllegalArgumentException();
            if(!node.path("findings").isArray()||node.path("findings").size()>4)throw new IllegalArgumentException();
            var findings=new ArrayList<Finding>();
            for(var row:node.get("findings")){
                requireFields(row,Set.of("title","reasoning","support","contradict"));
                var support=keys(row.get("support"),b.evidence.keySet(),5);
                var contradict=keys(row.get("contradict"),b.evidence.keySet(),5);
                if(support.isEmpty()||support.stream().anyMatch(contradict::contains))throw new IllegalArgumentException();
                findings.add(new Finding(text(row.get("title"),100),text(row.get("reasoning"),220),support,contradict));
            }
            var checks=keys(node.get("checks"),CHECKS.keySet(),4).stream().map(CHECKS::get).toList();
            var missing=new LinkedHashSet<>(keys(node.get("missing"),GAPS.keySet(),5).stream().map(GAPS::get).toList());
            if(!b.hasSeries())missing.add("没有通过质量和来源校验的时序数值证据。");
            if(b.coverage.stream().anyMatch(c->c.possiblyTruncated()||"PARTIAL".equals(c.status())))
                missing.add("部分记录或测点达到查询上限，本结果不代表整个时段。");
            if("LOW".equals(risk)&&(!b.hasSeries()||!missing.isEmpty()))risk="UNKNOWN";
            if(findings.isEmpty())return b.fallback("MODEL_NEEDS_MORE_EVIDENCE",
                    "模型没有给出可引用的观测结论，请核对证据或补采。"+String.join(" ",missing));
            return b.result("MODEL_RESULT","REVIEW_REQUIRED","DeepSeek 输出是辅助建议，须人工核对；不替代规则评分或现场决策。",
                    new Report(summary,risk,List.copyOf(findings),checks,List.copyOf(missing)));
        }catch(Exception e){return b.fallback("MODEL_INVALID_OUTPUT","模型输出或证据引用未通过校验，未展示模型结论。");}
    }

    private static boolean inWindow(Instant value,Request r){return value!=null&&!value.isBefore(r.from())&&!value.isAfter(r.to());}
    private static String validCode(String value,String label){
        if(value==null||!value.matches("[A-Za-z0-9_.-]{1,96}"))throw new ValidationException(label+"编码无效");
        return value.toUpperCase(Locale.ROOT);
    }
    private static String text(JsonNode node,int max){
        if(node==null||!node.isTextual())throw new IllegalArgumentException();
        var s=node.asText().strip();
        if(s.isEmpty()||s.length()>max||s.matches("(?s).*[\\p{Cntrl}<>].*"))throw new IllegalArgumentException();
        return s;
    }
    private static void requireFields(JsonNode node,Set<String> keys){
        if(node==null||!node.isObject()||node.size()!=keys.size()||keys.stream().anyMatch(k->!node.has(k)))
            throw new IllegalArgumentException();
    }
    private static List<String> keys(JsonNode array,Set<String> allowed,int max){
        if(array==null||!array.isArray()||array.size()>max)throw new IllegalArgumentException();
        var values=new LinkedHashSet<String>();
        for(var n:array)if(!n.isTextual()||!allowed.contains(n.asText())||!values.add(n.asText()))throw new IllegalArgumentException();
        return List.copyOf(values);
    }
    private static String metric(String unit){
        return switch(unit){
            case "°C","℃"->"TEMPERATURE";
            case "A","mA"->"CURRENT";
            case "V","kV"->"VOLTAGE";
            case "mm/s","mm/s RMS","m/s²","m/s2"->"VIBRATION";
            case "Pa","kPa","MPa","bar"->"PRESSURE";
            case "r/min","rpm"->"ROTATION_SPEED";
            case "kg","t"->"MASS";
            default->"OTHER";
        };
    }

    private static final class Bundle {
        final Mode mode;
        final String deviceCode;
        final Request input;
        final List<Coverage> coverage=new ArrayList<>();
        final List<Citation> citations=new ArrayList<>();
        final Set<Boolean> provenance=new HashSet<>();
        final Map<String,Map<String,Object>> evidence=new LinkedHashMap<>();
        Bundle(Mode mode,String deviceCode,Request input){this.mode=mode;this.deviceCode=deviceCode;this.input=input;}
        void cover(String category,String label,String state,int count,boolean truncated){
            coverage.add(new Coverage(category,label,state,count,truncated));
        }
        void add(String category,String label,String point,Instant from,Instant to,int count,boolean simulated,
                 Map<String,Object> summary){
            String id="E"+(evidence.size()+1);
            var anonymized=new LinkedHashMap<>(summary);
            anonymized.put("category",category);
            anonymized.put("recordCount",count);
            evidence.put(id,anonymized);
            citations.add(new Citation(id,category,label,point,from,to,count,simulated));
            provenance.add(simulated);
        }
        boolean hasSeries(){return citations.stream().anyMatch(c->c.category().equals("TELEMETRY"));}
        Result fallback(String code,String message){return result("RULES_MANUAL",code,message,null);}
        Result result(String status,String code,String message,Report report){
            return new Result(mode,status,code,message,MODEL,deviceCode,input.from(),input.to(),true,
                    List.copyOf(coverage),List.copyOf(citations),report);
        }
    }
}
