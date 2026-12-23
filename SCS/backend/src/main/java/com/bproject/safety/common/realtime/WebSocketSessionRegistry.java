package com.bproject.safety.common.realtime;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/**
 * WebSocket 在线会话注册表（单实例 Demo）。
 *
 * <p>多实例下的跨节点广播后续通过 Coreflux (MQTT) 解决，本阶段只做单实例。
 * 所有发送均为 best-effort：发送失败只记录日志，不影响业务写操作。</p>
 */
@Component
public class WebSocketSessionRegistry {

    private static final Logger log = LoggerFactory.getLogger(WebSocketSessionRegistry.class);

    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();
    @org.springframework.beans.factory.annotation.Autowired private LiveSessionAuthorization authorization;
    @org.springframework.beans.factory.annotation.Autowired private ScopedLiveEventPolicy scopedEvents;
    private final com.fasterxml.jackson.databind.ObjectMapper json=new com.fasterxml.jackson.databind.ObjectMapper();

    /** 复查-D7：慢客户端防护参数——发送阻塞超 2s 或缓冲超 256KB 即关闭该连接，不拖住业务提交线程。 */
    private static final int SEND_TIME_LIMIT_MS = 2000;
    private static final int SEND_BUFFER_LIMIT_BYTES = 256 * 1024;

    public void connect(WebSocketSession session) {
        // ConcurrentWebSocketSessionDecorator：并发发送安全 + 超时/缓冲上限（超限抛 SessionLimitExceeded 走 disconnect）
        sessions.put(session.getId(), new org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator(
                session, SEND_TIME_LIMIT_MS, SEND_BUFFER_LIMIT_BYTES));
        log.debug("WS connected: {} (online={})", session.getId(), sessions.size());
    }

    public void disconnect(WebSocketSession session) {
        sessions.remove(session.getId());
        // 连接关闭后清理该会话缓存的最近授权，避免缓存随会话数无限增长
        var value = session.getAttributes().get("SCS_WS_BINDING");
        if (value instanceof com.bproject.safety.config.ScsSessionRegistry.Session binding && authorization != null) {
            authorization.forget(binding.localSessionId());
        }
        log.debug("WS disconnected: {} (online={})", session.getId(), sessions.size());
    }

    public int onlineCount() {
        return sessions.size();
    }

    /**
     * 向全部在线连接广播文本消息；单个连接失败不影响其他连接。
     *
     * <p>IAM 抖动（{@link LiveSessionAuthorization.DeliverySuspendedException}）只跳过本次投递，
     * <b>不关闭连接</b>——否则一次 IAM 超时会把全部客户端踢下线并触发重连风暴。
     */
    public void broadcast(TextMessage message) {
        String type;com.fasterxml.jackson.databind.JsonNode event;
        try{event=json.readTree(message.getPayload());type=event.path("type").asText();}catch(Exception invalid){return;}
        var audience=scopedEvents==null?ScopedLiveEventPolicy.Audience.denied():scopedEvents.resolve(type,event.path("data"));
        TextMessage scopedMessage;
        try{scopedMessage=new TextMessage(json.writeValueAsString(Map.of("type",type,"eventId",event.path("eventId").asText(),"ts",event.path("ts").asText(),"data",Map.of("refresh",true))));}
        catch(Exception invalid){return;}
        for(var session:sessions.values())try{
            var actor=authorization==null?null:authorization.current(session);
            if(actor!=null&&actor.context()!=null){
                if(ScopedLiveEventPolicy.permits(actor,type,audience))send(session,scopedMessage);
            }else if((audience.legacy()||audience.globalReference())&&(authorization==null || authorization.permits(actor,type)))send(session,message);
        }catch(LiveSessionAuthorization.DeliverySuspendedException suspended){
            log.debug("IAM 暂不可用，跳过本次投递 session={}", session.getId());
        }catch(Exception revoked){closeUnauthorized(session);}
    }

    /** 周期扫描：只有明确撤销/绑定失效才断连；IAM 不可用时保持连接等下一轮。 */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=5000)
    public void sweepRevoked(){
        if(authorization==null)return;
        for(var session:sessions.values())try{
            authorization.current(session);
        }catch(LiveSessionAuthorization.DeliverySuspendedException suspended){
            log.debug("IAM 暂不可用，保留连接 session={}", session.getId());
        }catch(Exception revoked){closeUnauthorized(session);}
    }
    private void closeUnauthorized(WebSocketSession session){
        sessions.remove(session.getId());
        var value = session.getAttributes().get("SCS_WS_BINDING");
        if (value instanceof com.bproject.safety.config.ScsSessionRegistry.Session binding && authorization != null) {
            authorization.forget(binding.localSessionId());
        }
        try{session.close(org.springframework.web.socket.CloseStatus.POLICY_VIOLATION);}catch(Exception ignored){}
    }

    /** 向单个在线连接发送（pong 等回执），复用注册表里的并发装饰器，与广播路径同一把锁。 */
    public boolean sendTo(String sessionId, TextMessage message) {
        WebSocketSession session = sessions.get(sessionId);
        if (session == null) {
            return false;
        }
        try {
            synchronized (session) {
                session.sendMessage(message);
            }
            return true;
        } catch (IOException | RuntimeException ex) {
            log.warn("WS send failed to {}: {}", sessionId, ex.getMessage());
            sessions.remove(sessionId);
            return false;
        }
    }

    private void send(WebSocketSession session, TextMessage message) {
        if (!session.isOpen()) {
            sessions.remove(session.getId());
            return;
        }
        try {
            synchronized (session) {
                session.sendMessage(message);
            }
        } catch (IOException | RuntimeException ex) {
            log.warn("WS broadcast failed to {}: {}", session.getId(), ex.getMessage());
            sessions.remove(session.getId());
        }
    }
}
