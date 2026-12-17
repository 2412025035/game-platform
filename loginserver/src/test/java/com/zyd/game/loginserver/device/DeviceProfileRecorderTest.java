package com.zyd.game.loginserver.device;

import org.junit.jupiter.api.Test;

import com.zyd.game.loginserver.testsupport.FakeRedisNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 设备指纹与档案：规范化稳定、缺字段不合并、失败不抛出、多账号累计。
 */
class DeviceProfileRecorderTest {

    private final DeviceFingerprintService fingerprints = new DeviceFingerprintService();
    private final FakeRedisNode redis = new FakeRedisNode();
    private final DeviceProfileRecorder recorder = new DeviceProfileRecorder(fingerprints,
            new RedisDeviceRegistry(redis));

    @Test
    void sameDeviceWrittenDifferentlyHasSameId() {
        String a = fingerprints.deviceIdOf(DeviceFingerprint.of("DEV-1", "Windows", "1.0.0"));
        String b = fingerprints.deviceIdOf(DeviceFingerprint.of(" dev-1 ", "WINDOWS", " 1.0.0"));
        assertEquals(a, b);
    }

    @Test
    void differentFacilityIdHasDifferentId() {
        String a = fingerprints.deviceIdOf(DeviceFingerprint.of("DEV-1", "windows", "1.0.0"));
        String b = fingerprints.deviceIdOf(DeviceFingerprint.of("DEV-2", "windows", "1.0.0"));
        assertNotEquals(a, b);
    }

    @Test
    void missingFieldDoesNotMergeWithBlankField() {
        String withoutUa = fingerprints.deviceIdOf(DeviceFingerprint.of("DEV-1", "windows", "1.0.0"));
        String withBlankUa = fingerprints.deviceIdOf(
                new DeviceFingerprint("DEV-1", "windows", "1.0.0", "  ", null, null, null, null));
        assertEquals(withoutUa, withBlankUa);
        String withUa = fingerprints.deviceIdOf(
                new DeviceFingerprint("DEV-1", "windows", "1.0.0", "Mozilla/5.0", null, null, null, null));
        assertNotEquals(withoutUa, withUa);
    }

    @Test
    void emptyFingerprintHasNoId() {
        assertNull(fingerprints.deviceIdOf(DeviceFingerprint.of(null, " ", "")));
        assertNull(fingerprints.deviceIdOf(new DeviceFingerprint(null, null, null, null, null, null, null, null)));
    }

    @Test
    void firstPairIsNewAndCountAccumulatesAcrossAccounts() {
        DeviceFingerprint device = DeviceFingerprint.of("DEV-1", "windows", "1.0.0");
        DeviceProfileRecorder.Outcome first = recorder.record(device, 100);
        assertTrue(first.recorded());
        assertTrue(first.newPair());
        assertEquals(1, first.accountCount());

        DeviceProfileRecorder.Outcome repeat = recorder.record(device, 100);
        assertTrue(repeat.recorded());
        assertFalse(repeat.newPair());
        assertEquals(1, repeat.accountCount());

        DeviceProfileRecorder.Outcome secondAccount = recorder.record(device, 200);
        assertTrue(secondAccount.newPair());
        assertEquals(2, secondAccount.accountCount());
    }

    @Test
    void differentDevicesCountSeparately() {
        DeviceProfileRecorder.Outcome a = recorder.record(DeviceFingerprint.of("DEV-1", "windows", "1.0.0"), 100);
        DeviceProfileRecorder.Outcome b = recorder.record(DeviceFingerprint.of("DEV-2", "windows", "1.0.0"), 100);
        assertEquals(1, a.accountCount());
        assertEquals(1, b.accountCount());
    }

    @Test
    void noAccountIsNotRecorded() {
        DeviceProfileRecorder.Outcome outcome = recorder.record(DeviceFingerprint.of("DEV-1", "windows", "1.0.0"), 0);
        assertFalse(outcome.recorded());
    }

    @Test
    void storageFailureFailsOpen() {
        DeviceRegistry broken = new DeviceRegistry() {
            @Override
            public boolean markPair(String deviceId, long accountId, int ttlSeconds) {
                throw new IllegalStateException("redis down");
            }

            @Override
            public long increment(String counterKey, int ttlSeconds) {
                throw new IllegalStateException("redis down");
            }

            @Override
            public long currentCount(String counterKey) {
                throw new IllegalStateException("redis down");
            }
        };
        DeviceProfileRecorder failing = new DeviceProfileRecorder(fingerprints, broken);
        DeviceProfileRecorder.Outcome outcome = failing.record(DeviceFingerprint.of("DEV-1", "windows", "1.0.0"), 100);
        assertFalse(outcome.recorded());
        assertEquals(0, outcome.accountCount());
    }

    @Test
    void pairKeyExpiresAfterTtl() {
        DeviceProfileRecorder shortLived = new DeviceProfileRecorder(fingerprints,
                new RedisDeviceRegistry(redis), 60);
        shortLived.record(DeviceFingerprint.of("DEV-1", "windows", "1.0.0"), 100);
        redis.advanceSeconds(61);
        assertTrue(shortLived.record(DeviceFingerprint.of("DEV-1", "windows", "1.0.0"), 100).newPair());
    }
}
