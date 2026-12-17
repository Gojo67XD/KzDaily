package com.kzdailyrewards.model;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

public final class PlayerRecord {

    private final UUID uuid;
    private String name = "";
    private final Map<LocalDate, Long> dailySeconds = new TreeMap<>();
    private final Map<LocalDate, Long> unsavedDailyDeltas = new TreeMap<>();
    private final Set<LocalDate> qualificationNotificationsSent = new HashSet<>();

    private int currentStreak;
    private int longestStreak;
    private int totalQualifiedDays;
    private int completedStreakCycles;
    private int totalStreakRewardsClaimed;
    private int totalReferralRewardsClaimed;
    private LocalDate lastProcessedDate;
    private LocalDate lastQualifiedDate;
    private String pendingRewardId;
    private boolean rewardAttempted;
    private boolean referralMilestoneClaimed;
    private int streakSeasonalKeys;
    private int referralSeasonalKeys;
    private final Set<Integer> claimedStreakMilestones = new TreeSet<>();
    private final Set<Integer> claimedReferralMilestones = new TreeSet<>();
    private final List<QueuedReward> queuedRewards = new ArrayList<>();
    private final Set<String> pendingEnqueueIds = new HashSet<>();

    private long changeVersion;
    private long savedVersion;
    private long stateVersion;
    private long savedStateVersion;
    private boolean fullDaysSyncNeeded;
    private boolean adminOverwrite;

    public PlayerRecord(UUID uuid, String name) {
        this.uuid = uuid;
        this.name = name == null ? "" : name;
    }

    public UUID getUuid() {
        return uuid;
    }

    public synchronized String getName() {
        return name;
    }

    public synchronized void setName(String name) {
        if (name != null && !name.isBlank() && !name.equals(this.name)) {
            this.name = name;
            changeVersion++;
        }
    }

    public synchronized void addSeconds(LocalDate date, long seconds) {
        if (date == null || seconds <= 0) {
            return;
        }
        dailySeconds.merge(date, seconds, Long::sum);
        unsavedDailyDeltas.merge(date, seconds, Long::sum);
        changeVersion++;
    }

    public synchronized long getSeconds(LocalDate date) {
        return date == null ? 0L : dailySeconds.getOrDefault(date, 0L);
    }

    public synchronized Map<LocalDate, Long> getDailySecondsSnapshot() {
        return new TreeMap<>(dailySeconds);
    }

    public synchronized Set<LocalDate> getTrackedDatesSnapshot() {
        return Set.copyOf(dailySeconds.keySet());
    }

    public synchronized void loadDailySeconds(LocalDate date, long seconds) {
        if (date != null && seconds >= 0) {
            dailySeconds.put(date, seconds);
        }
    }

    public synchronized boolean hasQualificationNotificationSent(LocalDate date) {
        return qualificationNotificationsSent.contains(date);
    }

    public synchronized boolean markQualificationNotificationSent(LocalDate date) {
        if (date == null) {
            return false;
        }
        if (qualificationNotificationsSent.add(date)) {
            changeVersion++;
            return true;
        }
        return false;
    }

    public synchronized void loadQualificationNotification(LocalDate date) {
        if (date != null) {
            qualificationNotificationsSent.add(date);
        }
    }

    public synchronized int getCurrentStreak() {
        return currentStreak;
    }

    private void markStateChanged() {
        stateVersion++;
        changeVersion++;
    }

    public synchronized void markAdminOverwrite() {
        this.adminOverwrite = true;
        markStateChanged();
    }

    public synchronized void setCurrentStreak(int currentStreak) {
        int clamped = Math.max(0, currentStreak);
        if (clamped != this.currentStreak) {
            this.currentStreak = clamped;
            markStateChanged();
        }
    }

    public synchronized int getLongestStreak() {
        return longestStreak;
    }

    public synchronized void setLongestStreak(int longestStreak) {
        int clamped = Math.max(0, longestStreak);
        if (clamped != this.longestStreak) {
            this.longestStreak = clamped;
            markStateChanged();
        }
    }

    public synchronized LocalDate getLastProcessedDate() {
        return lastProcessedDate;
    }

    public synchronized void setLastProcessedDate(LocalDate lastProcessedDate) {
        if (lastProcessedDate == null ? this.lastProcessedDate != null : !lastProcessedDate.equals(this.lastProcessedDate)) {
            this.lastProcessedDate = lastProcessedDate;
            markStateChanged();
        }
    }

    public synchronized LocalDate getLastQualifiedDate() {
        return lastQualifiedDate;
    }

    public synchronized void setLastQualifiedDate(LocalDate lastQualifiedDate) {
        if (lastQualifiedDate == null ? this.lastQualifiedDate != null : !lastQualifiedDate.equals(this.lastQualifiedDate)) {
            this.lastQualifiedDate = lastQualifiedDate;
            markStateChanged();
        }
    }

    public synchronized String getPendingRewardId() {
        return pendingRewardId;
    }

    public synchronized void setPendingRewardId(String pendingRewardId) {
        if (pendingRewardId == null ? this.pendingRewardId != null : !pendingRewardId.equals(this.pendingRewardId)) {
            this.pendingRewardId = pendingRewardId;
            markStateChanged();
        }
    }

    public synchronized boolean isRewardAttempted() {
        return rewardAttempted;
    }

    public synchronized void setRewardAttempted(boolean rewardAttempted) {
        if (rewardAttempted != this.rewardAttempted) {
            this.rewardAttempted = rewardAttempted;
            markStateChanged();
        }
    }

    public synchronized boolean isReferralMilestoneClaimed() {
        return referralMilestoneClaimed;
    }

    public synchronized void setReferralMilestoneClaimed(boolean referralMilestoneClaimed) {
        if (referralMilestoneClaimed != this.referralMilestoneClaimed) {
            this.referralMilestoneClaimed = referralMilestoneClaimed;
            markStateChanged();
        }
    }

    public synchronized int getStreakSeasonalKeys() {
        return streakSeasonalKeys;
    }

    public synchronized void setStreakSeasonalKeys(int streakSeasonalKeys) {
        int clamped = Math.max(0, streakSeasonalKeys);
        if (clamped != this.streakSeasonalKeys) {
            this.streakSeasonalKeys = clamped;
            markStateChanged();
        }
    }

    public synchronized int getReferralSeasonalKeys() {
        return referralSeasonalKeys;
    }

    public synchronized void setReferralSeasonalKeys(int referralSeasonalKeys) {
        int clamped = Math.max(0, referralSeasonalKeys);
        if (clamped != this.referralSeasonalKeys) {
            this.referralSeasonalKeys = clamped;
            markStateChanged();
        }
    }

    public synchronized boolean hasClaimedStreakMilestone(int day) {
        return claimedStreakMilestones.contains(day);
    }

    public synchronized boolean markStreakMilestoneClaimed(int day) {
        if (claimedStreakMilestones.add(day)) {
            markStateChanged();
            return true;
        }
        return false;
    }

    public synchronized void clearClaimedStreakMilestones() {
        if (!claimedStreakMilestones.isEmpty()) {
            claimedStreakMilestones.clear();
            markStateChanged();
        }
    }

    public synchronized Set<Integer> getClaimedStreakMilestones() {
        return Set.copyOf(claimedStreakMilestones);
    }

    public synchronized void loadClaimedStreakMilestones(Set<Integer> days) {
        claimedStreakMilestones.clear();
        if (days != null) {
            claimedStreakMilestones.addAll(days);
        }
    }

    public synchronized boolean hasClaimedReferralMilestone(int milestone) {
        return claimedReferralMilestones.contains(milestone);
    }

    public synchronized boolean markReferralMilestoneClaimed(int milestone) {
        if (claimedReferralMilestones.add(milestone)) {
            markStateChanged();
            return true;
        }
        return false;
    }

    public synchronized void unmarkReferralMilestoneClaimed(int milestone) {
        if (claimedReferralMilestones.remove(milestone)) {
            markStateChanged();
        }
    }

    public synchronized void clearClaimedReferralMilestones() {
        if (!claimedReferralMilestones.isEmpty()) {
            claimedReferralMilestones.clear();
            markStateChanged();
        }
    }

    public synchronized int getTotalQualifiedDays() {
        return totalQualifiedDays;
    }

    public synchronized void incrementTotalQualifiedDays() {
        this.totalQualifiedDays++;
        markStateChanged();
    }

    public synchronized int getCompletedStreakCycles() {
        return completedStreakCycles;
    }

    public synchronized void incrementCompletedStreakCycles() {
        this.completedStreakCycles++;
        markStateChanged();
    }

    public synchronized int getTotalStreakRewardsClaimed() {
        return totalStreakRewardsClaimed;
    }

    public synchronized void incrementTotalStreakRewardsClaimed() {
        this.totalStreakRewardsClaimed++;
        markStateChanged();
    }

    public synchronized int getTotalReferralRewardsClaimed() {
        return totalReferralRewardsClaimed;
    }

    public synchronized void incrementTotalReferralRewardsClaimed() {
        this.totalReferralRewardsClaimed++;
        markStateChanged();
    }

    public synchronized Set<Integer> getClaimedReferralMilestones() {
        return Set.copyOf(claimedReferralMilestones);
    }

    public synchronized void loadClaimedReferralMilestones(Set<Integer> milestones) {
        claimedReferralMilestones.clear();
        if (milestones != null) {
            claimedReferralMilestones.addAll(milestones);
        }
    }

    public synchronized List<QueuedReward> getQueuedRewards() {
        return List.copyOf(queuedRewards);
    }

    public synchronized void addQueuedReward(QueuedReward reward) {
        if (reward == null) {
            return;
        }
        for (QueuedReward existing : queuedRewards) {
            if (existing.claimId().equals(reward.claimId())) {
                return;
            }
        }
        queuedRewards.add(reward);
        pendingEnqueueIds.add(reward.claimId());
        changeVersion++;
    }

    public synchronized boolean removeQueuedReward(String claimId) {
        pendingEnqueueIds.remove(claimId);
        boolean removed = queuedRewards.removeIf(r -> r.claimId().equals(claimId));
        if (removed) {
            changeVersion++;
        }
        return removed;
    }

    public synchronized void loadQueuedRewards(List<QueuedReward> rewards) {
        queuedRewards.clear();
        pendingEnqueueIds.clear();
        if (rewards != null) {
            queuedRewards.addAll(rewards);
        }
    }

    public synchronized void loadRewardFields(
            String name,
            int currentStreak,
            int longestStreak,
            LocalDate lastProcessedDate,
            LocalDate lastQualifiedDate,
            String pendingRewardId,
            boolean rewardAttempted,
            boolean referralMilestoneClaimed,
            int streakSeasonalKeys,
            int referralSeasonalKeys
    ) {
        if (name != null && !name.isBlank()) {
            this.name = name;
        }
        this.currentStreak = Math.max(0, currentStreak);
        this.longestStreak = Math.max(this.currentStreak, longestStreak);
        this.lastProcessedDate = lastProcessedDate;
        this.lastQualifiedDate = lastQualifiedDate;
        this.pendingRewardId = pendingRewardId;
        this.rewardAttempted = rewardAttempted;
        this.referralMilestoneClaimed = referralMilestoneClaimed;
        this.streakSeasonalKeys = Math.max(0, streakSeasonalKeys);
        this.referralSeasonalKeys = Math.max(0, referralSeasonalKeys);
    }

    public synchronized void loadTotals(
            int totalQualifiedDays,
            int completedStreakCycles,
            int totalStreakRewardsClaimed,
            int totalReferralRewardsClaimed
    ) {
        this.totalQualifiedDays = Math.max(0, totalQualifiedDays);
        this.completedStreakCycles = Math.max(0, completedStreakCycles);
        this.totalStreakRewardsClaimed = Math.max(0, totalStreakRewardsClaimed);
        this.totalReferralRewardsClaimed = Math.max(0, totalReferralRewardsClaimed);
    }

    public synchronized boolean isDirty() {
        return changeVersion != savedVersion;
    }

    public synchronized void markDirty() {
        fullDaysSyncNeeded = true;
        adminOverwrite = true;
        for (QueuedReward qr : queuedRewards) {
            pendingEnqueueIds.add(qr.claimId());
        }
        markStateChanged();
    }

    /**
     * Replaces DB-backed fields from a freshly loaded remote record while preserving unsaved local seconds deltas.
     */
    public synchronized void applyRemoteSnapshot(PlayerRecord remote) {
        if (remote == null || !uuid.equals(remote.getUuid())) {
            return;
        }
        Snapshot r = remote.snapshot();
        if (r.name() != null && !r.name().isBlank() && !r.name().equals("Unknown")) {
            this.name = r.name();
        }
        this.dailySeconds.clear();
        this.dailySeconds.putAll(r.dailySeconds());
        for (Map.Entry<LocalDate, Long> delta : this.unsavedDailyDeltas.entrySet()) {
            this.dailySeconds.merge(delta.getKey(), delta.getValue(), Long::sum);
        }
        this.qualificationNotificationsSent.addAll(r.qualificationNotifications());
        this.currentStreak = r.currentStreak();
        this.longestStreak = r.longestStreak();
        this.totalQualifiedDays = r.totalQualifiedDays();
        this.completedStreakCycles = r.completedStreakCycles();
        this.totalStreakRewardsClaimed = r.totalStreakRewardsClaimed();
        this.totalReferralRewardsClaimed = r.totalReferralRewardsClaimed();
        this.lastProcessedDate = r.lastProcessedDate();
        this.lastQualifiedDate = r.lastQualifiedDate();
        this.pendingRewardId = r.pendingRewardId();
        this.rewardAttempted = r.rewardAttempted();
        this.referralMilestoneClaimed = r.referralMilestoneClaimed();
        this.streakSeasonalKeys = r.streakSeasonalKeys();
        this.referralSeasonalKeys = r.referralSeasonalKeys();
        this.claimedStreakMilestones.clear();
        this.claimedStreakMilestones.addAll(r.claimedStreakMilestones());
        this.claimedReferralMilestones.clear();
        this.claimedReferralMilestones.addAll(r.claimedReferralMilestones());
        this.queuedRewards.clear();
        this.queuedRewards.addAll(r.queuedRewards());
        this.pendingEnqueueIds.clear();
        this.fullDaysSyncNeeded = false;
        this.adminOverwrite = false;
        this.savedStateVersion = this.stateVersion;
        if (this.unsavedDailyDeltas.isEmpty()) {
            this.savedVersion = this.changeVersion;
        }
    }

    /**
     * Non-destructively merges a legacy PlayerRecord into this record, keeping higher metrics and unioning dates.
     */
    public synchronized boolean mergeFrom(PlayerRecord legacy) {
        if (legacy == null || !uuid.equals(legacy.getUuid())) {
            return false;
        }
        Snapshot other = legacy.snapshot();
        boolean changed = false;

        if ((name == null || name.isBlank() || name.equals("Unknown"))
                && other.name() != null && !other.name().isBlank() && !other.name().equals("Unknown")) {
            name = other.name();
            changed = true;
        }

        for (Map.Entry<LocalDate, Long> entry : other.dailySeconds().entrySet()) {
            long incoming = Math.max(0L, entry.getValue());
            long current = dailySeconds.getOrDefault(entry.getKey(), -1L);
            if (incoming > current) {
                dailySeconds.put(entry.getKey(), incoming);
                changed = true;
            }
        }

        for (LocalDate notifyDate : other.qualificationNotifications()) {
            if (qualificationNotificationsSent.add(notifyDate)) {
                changed = true;
            }
        }

        if (other.currentStreak() > currentStreak
                || (currentStreak == 0 && other.lastProcessedDate() != null && lastProcessedDate == null)) {
            if (other.currentStreak() > currentStreak) {
                currentStreak = other.currentStreak();
                changed = true;
            }
        }
        if (other.longestStreak() > longestStreak) {
            longestStreak = other.longestStreak();
            changed = true;
        }
        if (currentStreak > longestStreak) {
            longestStreak = currentStreak;
            changed = true;
        }
        if (other.totalQualifiedDays() > totalQualifiedDays) {
            totalQualifiedDays = other.totalQualifiedDays();
            changed = true;
        }
        if (other.completedStreakCycles() > completedStreakCycles) {
            completedStreakCycles = other.completedStreakCycles();
            changed = true;
        }
        if (other.totalStreakRewardsClaimed() > totalStreakRewardsClaimed) {
            totalStreakRewardsClaimed = other.totalStreakRewardsClaimed();
            changed = true;
        }
        if (other.totalReferralRewardsClaimed() > totalReferralRewardsClaimed) {
            totalReferralRewardsClaimed = other.totalReferralRewardsClaimed();
            changed = true;
        }
        if (other.lastProcessedDate() != null
                && (lastProcessedDate == null || other.lastProcessedDate().isAfter(lastProcessedDate))) {
            lastProcessedDate = other.lastProcessedDate();
            changed = true;
        }
        if (other.lastQualifiedDate() != null
                && (lastQualifiedDate == null || other.lastQualifiedDate().isAfter(lastQualifiedDate))) {
            lastQualifiedDate = other.lastQualifiedDate();
            changed = true;
        }
        if ((pendingRewardId == null || pendingRewardId.isBlank())
                && other.pendingRewardId() != null && !other.pendingRewardId().isBlank()) {
            pendingRewardId = other.pendingRewardId();
            rewardAttempted = rewardAttempted || other.rewardAttempted();
            changed = true;
        }
        if (!referralMilestoneClaimed && other.referralMilestoneClaimed()) {
            referralMilestoneClaimed = true;
            changed = true;
        }
        if (other.streakSeasonalKeys() > streakSeasonalKeys) {
            streakSeasonalKeys = other.streakSeasonalKeys();
            changed = true;
        }
        if (other.referralSeasonalKeys() > referralSeasonalKeys) {
            referralSeasonalKeys = other.referralSeasonalKeys();
            changed = true;
        }
        if (claimedStreakMilestones.addAll(other.claimedStreakMilestones())) {
            changed = true;
        }
        if (claimedReferralMilestones.addAll(other.claimedReferralMilestones())) {
            changed = true;
        }
        for (QueuedReward qr : other.queuedRewards()) {
            boolean exists = queuedRewards.stream().anyMatch(e -> e.claimId().equals(qr.claimId()));
            if (!exists) {
                queuedRewards.add(qr);
                changed = true;
            }
        }

        if (changed) {
            changeVersion++;
        }
        return changed;
    }

    public synchronized void markSaved(long version) {
        markSaved(version, Map.of(), Set.of(), true, stateVersion, adminOverwrite);
    }

    public synchronized void markSaved(
            long version,
            Map<LocalDate, Long> savedDeltas,
            Set<String> savedEnqueueIds,
            boolean wasFullDaysSync
    ) {
        markSaved(version, savedDeltas, savedEnqueueIds, wasFullDaysSync, stateVersion, adminOverwrite);
    }

    public synchronized void markSaved(
            long version,
            Map<LocalDate, Long> savedDeltas,
            Set<String> savedEnqueueIds,
            boolean wasFullDaysSync,
            long savedStateVer,
            boolean wasAdminOverwrite
    ) {
        for (Map.Entry<LocalDate, Long> entry : savedDeltas.entrySet()) {
            long consumed = entry.getValue();
            if (consumed <= 0L) {
                continue;
            }
            Long current = unsavedDailyDeltas.get(entry.getKey());
            if (current == null) {
                continue;
            }
            long rem = current - consumed;
            if (rem <= 0L) {
                unsavedDailyDeltas.remove(entry.getKey());
            } else {
                unsavedDailyDeltas.put(entry.getKey(), rem);
            }
        }
        if (savedEnqueueIds != null && !savedEnqueueIds.isEmpty()) {
            pendingEnqueueIds.removeAll(savedEnqueueIds);
        }
        if (wasFullDaysSync) {
            fullDaysSyncNeeded = false;
        }
        if (wasAdminOverwrite && savedStateVer == stateVersion) {
            adminOverwrite = false;
        }
        savedStateVersion = Math.max(savedStateVersion, savedStateVer);
        if (unsavedDailyDeltas.isEmpty() && pendingEnqueueIds.isEmpty()) {
            savedVersion = version;
        } else {
            // Keep dirty if new ticks arrived concurrently during this flush.
            changeVersion++;
        }
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(
                uuid,
                name,
                new TreeMap<>(dailySeconds),
                new TreeMap<>(unsavedDailyDeltas),
                fullDaysSyncNeeded,
                stateVersion != savedStateVersion,
                adminOverwrite,
                stateVersion,
                Set.copyOf(qualificationNotificationsSent),
                currentStreak,
                longestStreak,
                totalQualifiedDays,
                completedStreakCycles,
                totalStreakRewardsClaimed,
                totalReferralRewardsClaimed,
                lastProcessedDate,
                lastQualifiedDate,
                pendingRewardId,
                rewardAttempted,
                referralMilestoneClaimed,
                streakSeasonalKeys,
                referralSeasonalKeys,
                Set.copyOf(claimedStreakMilestones),
                Set.copyOf(claimedReferralMilestones),
                List.copyOf(queuedRewards),
                Set.copyOf(pendingEnqueueIds),
                changeVersion
        );
    }

    public record Snapshot(
            UUID uuid,
            String name,
            Map<LocalDate, Long> dailySeconds,
            Map<LocalDate, Long> unsavedDailyDeltas,
            boolean fullDaysSyncNeeded,
            boolean stateDirty,
            boolean adminOverwrite,
            long stateVersion,
            Set<LocalDate> qualificationNotifications,
            int currentStreak,
            int longestStreak,
            int totalQualifiedDays,
            int completedStreakCycles,
            int totalStreakRewardsClaimed,
            int totalReferralRewardsClaimed,
            LocalDate lastProcessedDate,
            LocalDate lastQualifiedDate,
            String pendingRewardId,
            boolean rewardAttempted,
            boolean referralMilestoneClaimed,
            int streakSeasonalKeys,
            int referralSeasonalKeys,
            Set<Integer> claimedStreakMilestones,
            Set<Integer> claimedReferralMilestones,
            List<QueuedReward> queuedRewards,
            Set<String> pendingEnqueueIds,
            long version
    ) {
        public Snapshot(
                UUID uuid,
                String name,
                Map<LocalDate, Long> dailySeconds,
                Map<LocalDate, Long> unsavedDailyDeltas,
                boolean fullDaysSyncNeeded,
                Set<LocalDate> qualificationNotifications,
                int currentStreak,
                int longestStreak,
                int totalQualifiedDays,
                int completedStreakCycles,
                int totalStreakRewardsClaimed,
                int totalReferralRewardsClaimed,
                LocalDate lastProcessedDate,
                LocalDate lastQualifiedDate,
                String pendingRewardId,
                boolean rewardAttempted,
                boolean referralMilestoneClaimed,
                int streakSeasonalKeys,
                int referralSeasonalKeys,
                Set<Integer> claimedStreakMilestones,
                Set<Integer> claimedReferralMilestones,
                List<QueuedReward> queuedRewards,
                Set<String> pendingEnqueueIds,
                long version
        ) {
            this(
                    uuid, name, dailySeconds, unsavedDailyDeltas, fullDaysSyncNeeded,
                    false, false, 0L,
                    qualificationNotifications, currentStreak, longestStreak,
                    totalQualifiedDays, completedStreakCycles, totalStreakRewardsClaimed,
                    totalReferralRewardsClaimed, lastProcessedDate, lastQualifiedDate,
                    pendingRewardId, rewardAttempted, referralMilestoneClaimed,
                    streakSeasonalKeys, referralSeasonalKeys, claimedStreakMilestones,
                    claimedReferralMilestones, queuedRewards, pendingEnqueueIds, version
            );
        }
    }
}
