package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 工作量证明的比特统计与校验。 */
public class ProofOfWorkTest {

    /** 用例里的可解难度：搜索几千次以内。 */
    private static final int EASY_BITS = 12;

    @Test
    public void countsLeadingZeroBits() {
        assertEquals(0, ProofOfWork.leadingZeroBits(new byte[]{(byte) 0x80}));
        assertEquals(1, ProofOfWork.leadingZeroBits(new byte[]{(byte) 0x40}));
        assertEquals(8, ProofOfWork.leadingZeroBits(new byte[]{0, (byte) 0x80}));
        assertEquals(8 + 7, ProofOfWork.leadingZeroBits(new byte[]{0, 0x01}));
        assertEquals(16, ProofOfWork.leadingZeroBits(new byte[]{0, 0}));
    }

    @Test
    public void findsAndVerifiesASolution() {
        String prefix = "challenge-1";
        String nonce = solve(prefix, EASY_BITS);
        assertTrue(ProofOfWork.verify(prefix, EASY_BITS, nonce));
        // 同一个 nonce 对另一个前缀无效。
        assertFalse(ProofOfWork.verify("challenge-2", EASY_BITS, nonce));
    }

    @Test
    public void higherDifficultyThanSolutionIsRejected() {
        String prefix = "challenge-3";
        String nonce = solve(prefix, EASY_BITS);
        int actual = ProofOfWork.leadingZeroBits(ProofOfWork.digest(prefix + ":" + nonce));
        assertFalse(ProofOfWork.verify(prefix, actual + 1, nonce));
    }

    @Test
    public void rejectsMalformedInput() {
        assertFalse(ProofOfWork.verify(null, EASY_BITS, "x"));
        assertFalse(ProofOfWork.verify("", EASY_BITS, "x"));
        assertFalse(ProofOfWork.verify("p", EASY_BITS, null));
        assertFalse(ProofOfWork.verify("p", EASY_BITS, ""));
        assertFalse(ProofOfWork.verify("p", EASY_BITS, "x".repeat(ProofOfWork.MAX_NONCE_LENGTH + 1)));
        assertFalse(ProofOfWork.verify("p", ProofOfWork.MAX_DIFFICULTY_BITS + 1, "x"));
    }

    @Test
    public void zeroDifficultyAlwaysPasses() {
        assertTrue(ProofOfWork.verify("p", 0, "anything"));
    }

    private static String solve(String prefix, int bits) {
        for (int i = 0; i < 10_000_000; i++) {
            String nonce = Integer.toString(i);
            if (ProofOfWork.verify(prefix, bits, nonce)) {
                return nonce;
            }
        }
        throw new AssertionError("在预算内没找到解：" + prefix);
    }
}
