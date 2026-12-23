package com.mt.wms.deviceinbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;

class DeviceInboxConsumerTest {
    private static final String TOPIC = "wms/lab/devices/committed/v1";
    private final DeviceInbox inbox = mock(DeviceInbox.class);
    private final DeviceInboxConsumer consumer = new DeviceInboxConsumer(inbox,
            "tcp://127.0.0.1:1883", "lab-test", TOPIC, "device", "local-only");

    DeviceInboxConsumerTest() throws Exception {}

    @AfterEach void shutdown() { consumer.stop(); }

    @Test void onlyExplicitLocalPlaintextOrRemoteTls() {
        DeviceInboxConsumer.validate("ssl://example.invalid:8883","unit",TOPIC,"user","pass");
        for (String address : new String[]{"tcp://example.invalid:1883","tcp://127.0.0.1:0",
                "ssl://user:pass@example.invalid:8883", "ssl://example.invalid:8883/path",""})
            assertThrows(IllegalArgumentException.class, () ->
                    DeviceInboxConsumer.validate(address,"unit",TOPIC,"user","pass"));
        for (String topic : new String[]{"", "wms/+", "wms/#", "$SYS/status"})
            assertThrows(IllegalArgumentException.class, () ->
                    DeviceInboxConsumer.validate("tcp://127.0.0.1:1883","unit",topic,"user","pass"));
    }

    @Test void databaseFailureEscapesBeforeAck() throws Exception {
        var msg = message();
        var failure = new DataAccessResourceFailureException("fixture");
        doThrow(failure).when(inbox).storeMqtt(msg.getPayload());
        assertSame(failure, assertThrows(DataAccessResourceFailureException.class,
                () -> consumer.messageArrived(TOPIC, msg)));
    }

    @Test void badMessagesDoNotBlockFollowingDeliveries() throws Exception {
        var msg = message();
        doThrow(new IOException()).doThrow(new IllegalArgumentException()).doNothing()
                .when(inbox).storeMqtt(msg.getPayload());
        for (int i = 0; i < 3; i++) consumer.messageArrived(TOPIC, msg);
        verify(inbox,times(3)).storeMqtt(msg.getPayload());
    }

    @Test void skipsUnrelatedAndRetainedSnapshots() throws Exception {
        var msg = message();
        consumer.messageArrived("other", msg);
        msg.setRetained(true);
        consumer.messageArrived(TOPIC, msg);
        verifyNoInteractions(inbox);
        assertFalse(consumer.ready());
    }

    @Test void envelopeAndNestedIdMustMatch() {
        var jdbc = mock(JdbcClient.class);
        var store = new DeviceInbox(new ObjectMapper(), jdbc);
        String json = """
            {"schema_version":"b.device-committed.v1","event_id":"T:B:SIM-01:1","simulated":true,
            "wire_sha256":"%s","committed_ms":1,"event":{"schema_version":"b.device-event.v1",
            "event_id":"T:B:SIM-01:2","simulated":true,"device_id":"SIM-01","replayed":false,
            "observed_ts_ms":1,"source_ts_ms":null}}
            """.formatted("0".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> store.storeMqtt(json.getBytes(StandardCharsets.UTF_8)));
        assertThrows(IOException.class, () -> store.storeMqtt("{".getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> store.storeMqtt(new byte[1048577]));
        verifyNoInteractions(jdbc);
    }

    private static MqttMessage message() {
        var msg = new MqttMessage("unit".getBytes(StandardCharsets.UTF_8));
        msg.setQos(1);
        return msg;
    }
}
