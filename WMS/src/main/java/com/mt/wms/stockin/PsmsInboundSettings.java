package com.mt.wms.stockin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Credentials are supplied only by private server configuration, with no usable defaults. */
@Component
public final class PsmsInboundSettings {
    public static final String CALLBACK_URL="http://127.0.0.1:20910/api/integrations/wms/inbound-events";
    private final boolean enabled;
    private java.net.URI callback=java.net.URI.create(CALLBACK_URL);
    private int timeout=5,connectTimeout=2;
    private String gateway="",warehouse="",actor="";
    private boolean exchange;
    private int ttl;

    @org.springframework.beans.factory.annotation.Autowired
    void transport(@Value("${WMS_PSMS_CALLBACK_URL:}") String url,
                   @Value("${WMS_PSMS_ALLOWED_ORIGIN:}") String origin,
                   @Value("${WMS_PSMS_GATEWAY_IP:}") String gateway,
                   @Value("${WMS_PSMS_TIMEOUT_SECONDS:5}") int timeout,
                   @Value("${WMS_PSMS_CONNECT_SECONDS:2}") int connect){
        if(timeout<1||timeout>30||connect<1||connect>10)
            throw new IllegalStateException("PSMS 回调超时超出范围");
        this.timeout=timeout;this.connectTimeout=connect;
        if(!gateway.isEmpty()&&!gateway.matches("[0-9a-fA-F:.]+"))
            throw new IllegalStateException("仅接受网关的实际来源 IP");
        this.gateway=gateway;
        if(url.isBlank())return;
        java.net.URI u;
        try{u=java.net.URI.create(url);}catch(Exception invalid){throw new IllegalStateException("PSMS 回调地址格式错误");}
        boolean local="http".equals(u.getScheme())&&"127.0.0.1".equals(u.getHost())&&u.getPort()>0;
        boolean approved="https".equals(u.getScheme())&&("https://"+u.getRawAuthority()).equals(origin);
        if(u.getHost()==null||u.getRawUserInfo()!=null||u.getRawFragment()!=null||u.getRawQuery()!=null||
           !"/api/integrations/wms/inbound-events".equals(u.getRawPath())||(!local&&!approved))
            throw new IllegalStateException("PSMS 回调必须是固定本机路径或明确批准的 HTTPS 网关路径");
        callback=u;
    }
    @org.springframework.beans.factory.annotation.Autowired
    void operations(@Value("${WMS_PSMS_EX_ENABLED:false}") boolean ex,
                    @Value("${WMS_PSMS_WAREHOUSE_CODE:}") String wh,
                    @Value("${WMS_PSMS_ACTOR_CODE:}") String user,
                    @Value("${WMS_PSMS_RESERVATION_SECONDS:900}") int lifetime){
        if(ex&&(!enabled||wh.isBlank()||user.isBlank()||lifetime<5||lifetime>86400))
            throw new IllegalStateException("PSMS 扩展需要启用主开关并配置仓库、服务主体和预留有效期");
        exchange=ex;warehouse=wh;actor=user;ttl=lifetime;
    }
    private boolean deliveryEnabled;
    private boolean steel01;
    private boolean preflightOnly;
    private String callbackTask="";
    String callbackTask(){return callbackTask;}
    void requireWrite(){
        requireEnabled();
        if(preflightOnly)throw new PsmsInboundException(403,"PSMS_PREFLIGHT_ONLY","01 跨仅开放只读预检");
    }
    public boolean preflightOnly(){return preflightOnly;}
    public boolean steel01(){return steel01;}
    boolean bundles(){return steel01 || PortableBundles.enabled();}

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.core.env.Environment environment;

    @jakarta.annotation.PostConstruct
    void delivery() {
        boolean joint = environment.matchesProfiles("joint");
        steel01=environment.getProperty("WMS_PSMS_STEEL01_ENABLED", Boolean.class,false);
        deliveryEnabled = environment.getProperty("WMS_PSMS_CALLBACK_ENABLED", Boolean.class, false);
        preflightOnly=environment.getProperty("WMS_PSMS_PREFLIGHT_ONLY",Boolean.class,false);
        if(preflightOnly && !steel01)throw new IllegalStateException("只读预检要求启用 01 跨专项");
        if(steel01){
            boolean write=environment.getProperty("WMS_PSMS_STEEL01_WRITE_ENABLED",Boolean.class,false);
            if(!exchange() || PortableBundles.enabled() || (preflightOnly && write))
                throw new IllegalStateException("01 跨需要工艺扩展，禁止混用预检与写入或便携模式");
            preflightOnly=!write;
            callbackTask=environment.getProperty("WMS_PSMS_STEEL01_CALLBACK_TASK","").strip();
            if(deliveryEnabled && (!write || environment.matchesProfiles("panel") || !callbackTask.matches("[A-Za-z0-9_-]{1,64}")
                    || environment.getProperty("WMS_PSMS_CALLBACK_URL","").isBlank()
                    || (environment.matchesProfiles("prod","joint") && !"https".equals(callback.getScheme()))))
                throw new IllegalStateException("01 跨回调要求显式开放写入、指定单一任务和接收地址，公共环境仅限 HTTPS");
        }
        if (enabled && joint && deliveryEnabled && !"https".equals(callback.getScheme())) {
            throw new IllegalStateException("公共联调必须明确指定已批准的 HTTPS 回调");
        }
    }

    boolean canSendCallbacks() { return enabled && deliveryEnabled; }
    public boolean exchange(){return enabled&&exchange;}
    public String warehouse(){return warehouse;}
    public String actor(){return actor;}
    public int ttl(){return ttl;}
    public boolean approvedPeer(String ip){return !gateway.isBlank()&&gateway.equals(ip);}
    java.net.URI callback(){return callback;}
    int timeout(){return timeout;}
    int connectTimeout(){return connectTimeout;}
    private final String inboundToken,outboundToken,companyCode,ownerCode,projectId,regionId;
    public PsmsInboundSettings(@Value("${WMS_PSMS_ENABLED:false}") boolean enabled,
            @Value("${WMS_PSMS_INBOUND_TOKEN:}") String inboundToken,
            @Value("${WMS_PSMS_OUTBOUND_TOKEN:}") String outboundToken,
            @Value("${WMS_PSMS_COMPANY_CODE:}") String companyCode,
            @Value("${WMS_PSMS_OWNER_CODE:}") String ownerCode,
            @Value("${WMS_PSMS_PROJECT_ID:}") String projectId,
            @Value("${WMS_PSMS_REGION_ID:}") String regionId){
        this.enabled=enabled;this.inboundToken=inboundToken;this.outboundToken=outboundToken;
        this.companyCode=companyCode;this.ownerCode=ownerCode;
        this.projectId=projectId;this.regionId=regionId;
        if(enabled && (!validToken(inboundToken)||!validToken(outboundToken)||inboundToken.equals(outboundToken)
                ||companyCode.isBlank()||ownerCode.isBlank()||projectId.isBlank()||regionId.isBlank()))
            throw new IllegalStateException("PSMS联动需配置两份不同的服务凭据及明确公司、货主、项目、区域范围");
        if(enabled){com.bproject.iam.context.ScopeTriple.identifier(projectId,64);com.bproject.iam.context.ScopeTriple.identifier(regionId,64);}
    }
    private static boolean validToken(String token){return token.length()>=32&&token.length()<=256&&token.chars().allMatch(c->c>=33&&c<=126);}
    public boolean enabled(){return enabled;}
    public String companyCode(){return companyCode;}
    public String ownerCode(){return ownerCode;}
    public String projectId(){return projectId;}
    public String regionId(){return regionId;}
    String outboundToken(){return outboundToken;}
    public boolean accepts(String authorization){
        if(!enabled||authorization==null||!authorization.startsWith("Bearer "))return false;
        return MessageDigest.isEqual(inboundToken.getBytes(StandardCharsets.UTF_8),authorization.substring(7).getBytes(StandardCharsets.UTF_8));
    }
    void requireEnabled(){if(!enabled)throw new PsmsInboundException(503,"PSMS_DISABLED","调度入库联动尚未启用");}
    void requireScope(String company,String owner){
        if(!companyCode.equals(company)||!ownerCode.equals(owner))
            throw new PsmsInboundException(403,"PSMS_SCOPE_FORBIDDEN","公司或货主不在服务授权范围内");
    }
}
