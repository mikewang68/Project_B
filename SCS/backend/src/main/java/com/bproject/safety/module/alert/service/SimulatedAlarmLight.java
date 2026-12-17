package com.bproject.safety.module.alert.service;

import com.bproject.safety.module.alert.model.RiskLevels;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Writes auxiliary warnings to the loopback Modbus simulator and verifies its response. */
@Component
@Profile("psms-simulation & !server")
final class SimulatedAlarmLight {
    private static final int UNIT = 1;
    private static final int TIMEOUT_MS = 750;
    private static final int DURATION_SECONDS = 15;
    private final int port;

    SimulatedAlarmLight(@Value("${app.interlock.psms-simulation.alarm-light-port:0}") int port) {
        if (port < 0 || port > 65_535) throw new IllegalArgumentException("声光模拟器端口超出范围");
        this.port = port;
    }

    synchronized Receipt trigger(String riskCode) {
        if (port == 0) return new Receipt(false, "声光模拟端未配置");
        boolean urgent = RiskLevels.URGENT.equals(riskCode);
        int color = urgent ? 3 : 2;
        int lightBits = urgent ? 1 : 2;
        int buzzer = urgent ? 3 : 2;
        String colorName = urgent ? "红灯" : "橙灯";
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), TIMEOUT_MS);
            socket.setSoTimeout(TIMEOUT_MS);
            var input = new DataInputStream(socket.getInputStream());
            var output = new DataOutputStream(socket.getOutputStream());
            Status before = readStatus(input, output, 1);
            byte[] command = ByteBuffer.allocate(11).putShort((short) 0).putShort((short) 3)
                    .put((byte) 6).putShort((short) lightBits).putShort((short) buzzer)
                    .putShort((short) DURATION_SECONDS).array();
            ByteBuffer echoed = exchange(input, output, 2, 16, command, 4);
            if (echoed.getShort() != 0 || echoed.getShort() != 3) throw new IOException("写入地址或数量不匹配");
            Status after = readStatus(input, output, 3);
            String observed = "灯色=" + after.color() + "，触发序号 " + before.sequence() + " → " + after.sequence();
            if (after.color() != color || after.sequence() != ((before.sequence() + 1) & 0xffff)) {
                return new Receipt(false, "声光回读与指令不符（" + observed + "）");
            }
            return new Receipt(true, "声光设备已回读，" + colorName + "，蜂鸣模式 " + buzzer + "，" + observed);
        } catch (SocketTimeoutException exception) {
            return new Receipt(false, "声光回执超时，执行状态待人工确认");
        } catch (IOException exception) {
            return new Receipt(false, "声光模拟端连接或协议异常，执行状态待人工确认");
        }
    }

    private static Status readStatus(DataInputStream input, DataOutputStream output, int transaction) throws IOException {
        ByteBuffer status = exchange(input, output, transaction, 3, new byte[]{0x10, 0, 0, 3}, 7);
        if (status.get() != 6) throw new IOException("状态寄存器字节数不匹配");
        int color = Short.toUnsignedInt(status.getShort());
        status.getShort();
        return new Status(color, Short.toUnsignedInt(status.getShort()));
    }

    private static ByteBuffer exchange(DataInputStream input, DataOutputStream output, int transaction,
                                       int function, byte[] request, int responseBytes) throws IOException {
        output.writeShort(transaction);
        output.writeShort(0);
        output.writeShort(request.length + 2);
        output.writeByte(UNIT);
        output.writeByte(function);
        output.write(request);
        output.flush();
        if (input.readUnsignedShort() != transaction || input.readUnsignedShort() != 0
                || input.readUnsignedShort() != responseBytes + 2 || input.readUnsignedByte() != UNIT
                || input.readUnsignedByte() != function) {
            throw new IOException("Modbus 响应帧不匹配");
        }
        byte[] reply = new byte[responseBytes];
        input.readFully(reply);
        return ByteBuffer.wrap(reply);
    }

    record Receipt(boolean confirmed, String detail) {}

    private record Status(int color, int sequence) {}
}
