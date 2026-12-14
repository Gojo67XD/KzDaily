package com.kzdailyrewards;

import com.kzdailyrewards.config.RewardConfig;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

final class RewardConfigCycleTest {

    @Test
    void referralCycleResetsToZeroWhilePreservingLifetimeTotalCount() throws Exception {
        var config = buildConfig(true, 30, true, 10, Set.of(1, 5, 10));

        assertEquals(0, config.getReferralCycleProgress(0));
        assertEquals(1, config.getReferralCycleProgress(1));
        assertEquals(1, config.getEffectiveReferralEventProgress(1));
        assertEquals(0, config.getCompletedReferralCycles(1));

        assertEquals(9, config.getReferralCycleProgress(9));
        assertEquals(9, config.getEffectiveReferralEventProgress(9));

        // Upon hitting highest configured number (10), effective milestone check sees 10,
        // then cycle progress resets to 0 while completed cycle count reaches 1.
        assertEquals(10, config.getEffectiveReferralEventProgress(10));
        assertEquals(0, config.getReferralCycleProgress(10));
        assertEquals(1, config.getCompletedReferralCycles(10));

        // 11th lifetime referral enters cycle 2 as milestone progress 1.
        assertEquals(1, config.getReferralCycleProgress(11));
        assertEquals(1, config.getEffectiveReferralEventProgress(11));
        assertEquals(1, config.getCompletedReferralCycles(11));

        var nextAfterTen = config.getNextReferralReward(10, Set.of());
        assertNotNull(nextAfterTen);
        assertEquals(1, nextAfterTen.milestone());
    }

    private static RewardConfig buildConfig(
            boolean resetStreak,
            int cycleDays,
            boolean resetRef,
            int cycleReferrals,
            Set<Integer> refMilestones
    ) throws Exception {
        NavigableMap<Integer, com.kzdailyrewards.model.RewardDefinition> streakMap = new TreeMap<>();
        streakMap.put(30, new com.kzdailyrewards.model.RewardDefinition(
                30, "Day 30", java.util.List.of("say ok"), "", "", false, true
        ));
        NavigableMap<Integer, com.kzdailyrewards.model.RewardDefinition> refMap = new TreeMap<>();
        for (Integer m : refMilestones) {
            refMap.put(m, new com.kzdailyrewards.model.RewardDefinition(
                    m, "Ref " + m, java.util.List.of("say ok"), "", "", false, true
            ));
        }
        Constructor<RewardConfig> ctor = RewardConfig.class.getDeclaredConstructor(
                boolean.class,
                int.class,
                boolean.class,
                int.class,
                NavigableMap.class,
                NavigableMap.class,
                com.kzdailyrewards.config.GuildMultiplierSettings.class
        );
        ctor.setAccessible(true);
        return ctor.newInstance(
                resetStreak,
                cycleDays,
                resetRef,
                cycleReferrals,
                streakMap,
                refMap,
                com.kzdailyrewards.config.GuildMultiplierSettings.disabled()
        );
    }
}
