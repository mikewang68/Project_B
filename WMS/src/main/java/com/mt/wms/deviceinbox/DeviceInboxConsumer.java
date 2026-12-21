package com.mt.wms.deviceinbox;

import org.apache.rocketmq.acl.common.AclClientRPCHook;
import org.apache.rocketmq.acl.common.SessionCredentials;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.consumer.rebalance.AllocateMessageQueueAveragely;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "wms.device-inbox.mq-enabled", havingValue = "true")
class DeviceInboxConsumer {
    private static final Logger log = LoggerFactory.getLogger(DeviceInboxConsumer.class);

    @Bean(initMethod = "start", destroyMethod = "shutdown")
    DefaultMQPushConsumer deviceConsumer(DeviceInbox inbox,
            @Value("${wms.device-inbox.consumer-group}") String group,
            @Value("${wms.device-inbox.nameserver}") String nameserver,
            @Value("${wms.device-inbox.access-key}") String accessKey,
            @Value("${wms.device-inbox.secret-key}") String secretKey,
            @Value("${wms.device-inbox.api-timeout-ms}") int apiTimeoutMs) throws Exception {
        if (group.isBlank() || nameserver.isBlank() || accessKey.isBlank() || secretKey.isBlank())
            throw new IllegalArgumentException("设备消息连接配置不完整");
        if (apiTimeoutMs < 1000 || apiTimeoutMs > 60000)
            throw new IllegalArgumentException("设备消息请求超时配置应为 1000 到 60000 毫秒");
        inbox.verifyStorage();
        var consumer = new DefaultMQPushConsumer(group,
                new AclClientRPCHook(new SessionCredentials(accessKey, secretKey)),
                new AllocateMessageQueueAveragely());
        consumer.setNamesrvAddr(nameserver);
        consumer.setMqClientApiTimeout(apiTimeoutMs);
        consumer.setVipChannelEnabled(false);
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        consumer.setConsumeMessageBatchMaxSize(1);
        consumer.subscribe("b-device-committed-v1", "*");
        consumer.registerMessageListener((MessageListenerConcurrently) (messages, context) -> {
            try {
                for (var message : messages) inbox.store(message.getKeys(), message.getBody());
                return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
            } catch (Exception failure) {
                log.warn("设备消息暂未入库，等待重投。类型={}", failure.getClass().getSimpleName());
                return ConsumeConcurrentlyStatus.RECONSUME_LATER;
            }
        });
        return consumer;
    }
}
