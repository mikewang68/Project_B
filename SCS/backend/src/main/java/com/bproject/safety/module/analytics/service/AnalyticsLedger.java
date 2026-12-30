package com.bproject.safety.module.analytics.service;

import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.collision.model.DemoCollisionDevice;
import com.bproject.safety.module.personnel.model.DemoPersonnel;
import com.bproject.safety.module.projection.shared.RiskClassifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 统计分析事件对象 → 实时业务台账（人员定位 / 设备防碰撞）的统一编号解析。
 *
 * <p>告警快照里的对象文本可能是旧编号（G-CRANE-01 / P-1003 / 工号 T-xxxxxx）或纯中文名。
 * 统计分析的设备/人员维度统一解析为实时台账主键，前端才能直接跳转设备/人员详情；
 * 解析不到台账时保留提取到的原始编号并标记 linked=false，不伪造匹配。</p>
 */
final class AnalyticsLedger {

    record DeviceRef(String id, String name, boolean linked) {
    }

    record PersonRef(String id, String name, String team, boolean linked) {
    }

    private static final Pattern DEVICE_TOKEN = Pattern.compile("[A-Z]+(?:-[A-Z]+)*-\\d+");
    private static final Pattern PERSON_TOKEN = Pattern.compile("P-[A-Za-z0-9]+(?:-[A-Za-z0-9]+)*");
    private static final Pattern JOB_NO_TOKEN = Pattern.compile("[A-Z]-\\d{4,}");

    private final Map<String, DemoPersonnel> personsById = new LinkedHashMap<>();
    private final Map<String, DemoPersonnel> personsByJobNo = new LinkedHashMap<>();
    private final List<DemoPersonnel> personsByLongestName = new ArrayList<>();
    private final Map<String, DemoCollisionDevice> devicesById = new LinkedHashMap<>();
    private final List<DemoCollisionDevice> devicesByLongestName = new ArrayList<>();

    AnalyticsLedger(List<DemoPersonnel> personnel, List<DemoCollisionDevice> devices) {
        if (personnel != null) {
            for (DemoPersonnel p : personnel) {
                if (p == null || p.isDeleted || p.id == null || p.id.isBlank()) continue;
                personsById.put(normalizeKey(p.id), p);
                if (p.jobNo != null && !p.jobNo.isBlank()) {
                    personsByJobNo.put(normalizeKey(p.jobNo), p);
                }
                if (p.name != null && !p.name.isBlank()) {
                    personsByLongestName.add(p);
                }
            }
        }
        if (devices != null) {
            for (DemoCollisionDevice d : devices) {
                if (d == null || d.isDeleted || d.id == null || d.id.isBlank()) continue;
                devicesById.put(normalizeKey(d.id), d);
                if (d.name != null && !d.name.isBlank()) {
                    devicesByLongestName.add(d);
                }
            }
        }
        personsByLongestName.sort(Comparator.comparingInt((DemoPersonnel p) -> p.name.length()).reversed());
        devicesByLongestName.sort(Comparator.comparingInt((DemoCollisionDevice d) -> d.name.length()).reversed());
    }

    /** 能让 {@link #resolveDevice} 归到该设备的全部文本线索：编号、归一编号、台账名称。 */
    List<String> deviceSearchTerms(String id) {
        List<String> terms = new ArrayList<>();
        String canonical = normalizeDeviceId(id);
        terms.add(id);
        terms.add(canonical);
        DemoCollisionDevice device = devicesById.get(normalizeKey(canonical));
        if (device != null) {
            terms.add(device.name);
        }
        return terms;
    }

    /** 能让 {@link #resolvePerson} 归到该人员的全部文本线索：编号、姓名、工号。 */
    List<String> personSearchTerms(String id) {
        List<String> terms = new ArrayList<>();
        terms.add(id);
        DemoPersonnel person = personsById.get(normalizeKey(id));
        if (person != null) {
            terms.add(person.name);
            terms.add(person.jobNo);
        }
        return terms;
    }

    PersonRef resolvePerson(DemoAlert alert) {
        if (alert == null) return null;
        String target = safe(alert.target);
        String key = safe(alert.dedupKey).trim();
        if (key.startsWith("PERSON_INTRUSION:") || key.startsWith("PERSON_BUFFER_WARNING:")) {
            String[] parts = key.split(":");
            if (parts.length >= 2) {
                String id = parts[1].trim();
                DemoPersonnel ledger = personsById.get(normalizeKey(id));
                if (ledger != null) {
                    return new PersonRef(ledger.id, ledger.name == null ? ledger.id : ledger.name,
                            ledger.team == null ? "" : ledger.team, true);
                }
                return new PersonRef(id, RiskClassifier.personNameOf(target, id), "", false);
            }
        }
        // 中文姓名 / 工号匹配实时人员台账
        for (DemoPersonnel p : personsByLongestName) {
            if (p.name.length() >= 2 && target.contains(p.name)) {
                return new PersonRef(p.id, p.name, p.team == null ? "" : p.team, true);
            }
        }
        for (DemoPersonnel p : personsByLongestName) {
            if (p.jobNo != null && !p.jobNo.isBlank() && containsToken(target, p.jobNo)) {
                return new PersonRef(p.id, p.name == null ? p.id : p.name,
                        p.team == null ? "" : p.team, true);
            }
        }
        Matcher m = PERSON_TOKEN.matcher(target);
        if (m.find()) {
            String id = m.group();
            return new PersonRef(id, RiskClassifier.personNameOf(target, id), "", false);
        }
        return null;
    }

    DeviceRef resolveDevice(DemoAlert alert) {
        if (alert == null) return null;
        String key = safe(alert.dedupKey).trim();
        if (key.startsWith("COLLISION:")) {
            String[] parts = key.split(":");
            DeviceRef fallback = null;
            for (int i = 1; i < Math.min(parts.length, 3); i++) {
                String raw = parts[i].trim();
                if (raw.isEmpty()) continue;
                String normalized = normalizeDeviceId(raw);
                DemoCollisionDevice ledger = devicesById.get(normalizeKey(normalized));
                if (ledger != null) {
                    return new DeviceRef(ledger.id, ledger.name == null ? ledger.id : ledger.name, true);
                }
                if (fallback == null) {
                    fallback = new DeviceRef(normalized, deviceName(normalized), false);
                }
            }
            return fallback;
        }
        if (key.startsWith("PERSON_")) {
            return null;
        }
        String target = safe(alert.target);
        // 中文设备名称匹配实时设备台账（如“转运车辆 07 / 翻箱机 02”）
        for (DemoCollisionDevice d : devicesByLongestName) {
            if (d.name.length() >= 2 && target.contains(d.name)) {
                return new DeviceRef(d.id, d.name, true);
            }
        }
        DeviceRef fallback = null;
        Matcher m = DEVICE_TOKEN.matcher(target);
        while (m.find()) {
            String raw = m.group();
            // 人员编号/工号不是设备编号
            if (raw.startsWith("P-") || JOB_NO_TOKEN.matcher(raw).matches()) continue;
            String normalized = normalizeDeviceId(raw);
            DemoCollisionDevice ledger = devicesById.get(normalizeKey(normalized));
            if (ledger != null) {
                return new DeviceRef(ledger.id, ledger.name == null ? ledger.id : ledger.name, true);
            }
            if (fallback == null) {
                fallback = new DeviceRef(normalized, deviceName(normalized), false);
            }
        }
        return fallback;
    }

    /** 旧设备编号别名归一（G-CRANE-01 → CRANE-01）。 */
    static String normalizeDeviceId(String id) {
        if (id == null) return null;
        String raw = id.trim();
        if (raw.startsWith("G-CRANE-")) {
            return "CRANE-" + raw.substring("G-CRANE-".length());
        }
        return raw;
    }

    private static String deviceName(String id) {
        if (id != null && id.startsWith("CRANE-")) {
            return "龙门吊 " + id.substring(id.lastIndexOf('-') + 1);
        }
        return RiskClassifier.deviceNameOf(id);
    }

    private static boolean containsToken(String text, String token) {
        int idx = text.indexOf(token);
        while (idx >= 0) {
            boolean leftOk = idx == 0 || !Character.isLetterOrDigit(text.charAt(idx - 1));
            int end = idx + token.length();
            boolean rightOk = end >= text.length() || !Character.isLetterOrDigit(text.charAt(end));
            if (leftOk && rightOk) return true;
            idx = text.indexOf(token, idx + 1);
        }
        return false;
    }

    private static String normalizeKey(String v) {
        return v == null ? "" : v.trim().toLowerCase(Locale.ROOT);
    }

    private static String safe(String v) {
        return v == null ? "" : v;
    }
}
