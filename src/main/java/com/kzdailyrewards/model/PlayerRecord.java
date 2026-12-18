package com.kzdailyrewards.model;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

public final class PlayerRecord {

    public enum DirtyField {
        NAME,
        CURRENT_STREAK,
        LONGEST_STREAK,
        TOTAL_QUALIFIED_DAYS,
        COMPLETED_STREAK_CYCLES,
        TOTAL_STREAK_REWARDS,
        TOTAL_REFERRAL_REWARDS,
        LAST_PROCESSED_DATE,
        LAST_QUALIFIED_DATE,
        PENDING_REWARD,
        REFERRAL_MILESTONE_FLAG,
        STREAK_SEASONAL_KEYS,
        REFERRAL_SEASONAL_KEYS,
        CLAIMED_STREAK_MILESTONES,
        CLAIMED_REFERRAL_MILESTONES,
        QUALIFICATION_NOTIFICATIONS,
        QUEUED_REWARDS
    }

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
    private final EnumSet<DirtyField> dirtyFields = EnumSet.noneOf(DirtyField.class);

    private long changeVersion;
    private long savedVersion;
    private long stateVersion;
    private long savedStateVersion;
    private long lastModifiedAt;
    private long remoteVersion;
    private boolean cycleResetPending;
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
            dirtyFields.add(DirtyField.NAME);
            lastModifiedAt = System.currentTimeMillis();
            changeVersion++;
        }
    }

    public synchronized void addSeconds(LocalDate date, long seconds) {
        if (date == null || seconds <= 0) {
            return;
        }
        dailySeconds.merge(date, seconds, Long::sum);
        unsavedDailyDeltas.merge(date, seconds, Long::sum);
        lastModifiedAt = System.currentTimeMillis();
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
            dirtyFields.add(DirtyField.QUALIFICATION_NOTIFICATIONS);
            lastModifiedAt = System.currentTimeMillis();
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

    private void markStateChanged(DirtyField field) {
        if (field != null) {
            dirtyFields.add(field);
        }
        lastModifiedAt = System.currentTimeMillis();
        stateVersion++;
        changeVersion++;
    }

    public synchronized void markAdminOverwrite() {
        this.adminOverwrite = true;
        dirtyFields.add(DirtyField.CURRENT_STREAK);
        dirtyFields.add(DirtyField.LONGEST_STREAK);
        dirtyFields.add(DirtyField.CLAIMED_STREAK_MILESTONES);
        markStateChanged(DirtyField.PENDING_REWARD);
    }

    public synchronized void setCurrentStreak(int currentStreak) {
        int clamped = Math.max(0, currentStreak);
        if (clamped != this.currentStreak) {
            this.currentStreak = clamped;
            markStateChanged(DirtyField.CURRENT_STREAK);
        }
    }

    public synchronized int getLongestStreak() {
        return longestStreak;
    }

    public synchronized void setLongestStreak(int longestStreak) {
        int clamped = Math.max(0, longestStreak);
        if (clamped != this.longestStreak) {
            this.longestStreak = clamped;
            markStateChanged(DirtyField.LONGEST_STREAK);
        }
    }

    public synchronized LocalDate getLastProcessedDate() {
        return lastProcessedDate;
    }

    public synchronized void setLastProcessedDate(LocalDate lastProcessedDate) {
        if (lastProcessedDate == null ? this.lastProcessedDate != null : !lastProcessedDate.equals(this.lastProcessedDate)) {
            this.lastProcessedDate = lastProcessedDate;
            markStateChanged(DirtyField.LAST_PROCESSED_DATE);
        }
    }

    public synchronized LocalDate getLastQualifiedDate() {
        return lastQualifiedDate;
    }

    public synchronized void setLastQualifiedDate(LocalDate lastQualifiedDate) {
        if (lastQualifiedDate == null ? this.lastQualifiedDate != null : !lastQualifiedDate.equals(this.lastQualifiedDate)) {
            this.lastQualifiedDate = lastQualifiedDate;
            markStateChanged(DirtyField.LAST_QUALIFIED_DATE);
        }
    }

    public synchronized String getPendingRewardId() {
        return pendingRewardId;
    }

    public synchronized void setPendingRewardId(String pendingRewardId) {
        if (pendingRewardId == null ? this.pendingRewardId != null : !pendingRewardId.equals(this.pendingRewardId)) {
            this.pendingRewardId = pendingRewardId;
            markStateChanged(DirtyField.PENDING_REWARD);
        }
    }

    public synchronized boolean isRewardAttempted() {
        return rewardAttempted;
    }

    public synchronized void setRewardAttempted(boolean rewardAttempted) {
        if (rewardAttempted != this.rewardAttempted) {
            this.rewardAttempted = rewardAttempted;
            markStateChanged(DirtyField.PENDING_REWARD);
        }
    }

    public synchronized boolean isReferralMilestoneClaimed() {
        return referralMilestoneClaimed;
    }

    public synchronized void setReferralMilestoneClaimed(boolean referralMilestoneClaimed) {
        if (referralMilestoneClaimed != this.referralMilestoneClaimed) {
            this.referralMilestoneClaimed = referralMilestoneClaimed;
            markStateChanged(DirtyField.REFERRAL_MILESTONE_FLAG);
        }
    }

    public synchronized int getStreakSeasonalKeys() {
        return streakSeasonalKeys;
    }

    public synchronized void setStreakSeasonalKeys(int streakSeasonalKeys) {
        int clamped = Math.max(0, streakSeasonalKeys);
        if (clamped != this.streakSeasonalKeys) {
            this.streakSeasonalKeys = clamped;
            markStateChanged(DirtyField.STREAK_SEASONAL_KEYS);
        }
    }

    public synchronized int getReferralSeasonalKeys() {
        return referralSeasonalKeys;
    }

    public synchronized void setReferralSeasonalKeys(int referralSeasonalKeys) {
        int clamped = Math.max(0, referralSeasonalKeys);
        if (clamped != this.referralSeasonalKeys) {
            this.referralSeasonalKeys = clamped;
            markStateChanged(DirtyField.REFERRAL_SEASONAL_KEYS);
        }
    }

    public synchronized boolean hasClaimedStreakMilestone(int day) {
        return claimedStreakMilestones.contains(day);
    }

    public synchronized boolean markStreakMilestoneClaimed(int day) {
        if (claimedStreakMilestones.add(day)) {
            markStateChanged(DirtyField.CLAIMED_STREAK_MILESTONES);
            return true;
        }
        return false;
    }

    public synchronized void clearClaimedStreakMilestones() {
        if (!claimedStreakMilestones.isEmpty()) {
            claimedStreakMilestones.clear();
            cycleResetPending = true;
            markStateChanged(DirtyField.CLAIMED_STREAK_MILESTONES);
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
            markStateChanged(DirtyField.CLAIMED_REFERRAL_MILESTONES);
            return true;
        }
        return false;
    }

    public synchronized void unmarkReferralMilestoneClaimed(int milestone) {
        if (claimedReferralMilestones.remove(milestone)) {
            markStateChanged(DirtyField.CLAIMED_REFERRAL_MILESTONES);
        }
    }

    public synchronized void clearClaimedReferralMilestones() {
        if (!claimedReferralMilestones.isEmpty()) {
            claimedReferralMilestones.clear();
            cycleResetPending = true;
            markStateChanged(DirtyField.CLAIMED_REFERRAL_MILESTONES);
        }
    }

    public synchronized int getTotalQualifiedDays() {
        return totalQualifiedDays;
    }

    public synchronized void incrementTotalQualifiedDays() {
        this.totalQualifiedDays++;
        markStateChanged(DirtyField.TOTAL_QUALIFIED_DAYS);
    }

    public synchronized int getCompletedStreakCycles() {
        return completedStreakCycles;
    }

    public synchronized void incrementCompletedStreakCycles() {
        this.completedStreakCycles++;
        markStateChanged(DirtyField.COMPLETED_STREAK_CYCLES);
    }

    public synchronized int getTotalStreakRewardsClaimed() {
        return totalStreakRewardsClaimed;
    }

    public synchronized void incrementTotalStreakRewardsClaimed() {
        this.totalStreakRewardsClaimed++;
        markStateChanged(DirtyField.TOTAL_STREAK_REWARDS);
    }

    public synchronized int getTotalReferralRewardsClaimed() {
        return totalReferralRewardsClaimed;
    }

    public synchronized void incrementTotalReferralRewardsClaimed() {
        this.totalReferralRewardsClaimed++;
        markStateChanged(DirtyField.TOTAL_REFERRAL_REWARDS);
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
        dirtyFields.add(DirtyField.QUEUED_REWARDS);
        lastModifiedAt = System.currentTimeMillis();
        changeVersion++;
    }

    public synchronized boolean removeQueuedReward(String claimId) {
        pendingEnqueueIds.remove(claimId);
        boolean removed = queuedRewards.removeIf(r -> r.claimId().equals(claimId));
        if (removed) {
            lastModifiedAt = System.currentTimeMillis();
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

    public synchronized void setRemoteVersion(long remoteVersion) {
        this.remoteVersion = Math.max(this.remoteVersion, remoteVersion);
    }

    public synchronized long getRemoteVersion() {
        return remoteVersion;
    }

    public synchronized long getStateVersion() {
        return stateVersion;
    }

    public synchronized long getLastPersistedVersion() {
        return savedStateVersion;
    }

    public synchronized long getLastModifiedAt() {
        return lastModifiedAt;
    }

    public synchronized Set<DirtyField> getDirtyFields() {
        return dirtyFields.isEmpty() ? Set.of() : Set.copyOf(dirtyFields);
    }

    public synchronized boolean isDirty() {
        return changeVersion != savedVersion;
    }

    public synchronized void markDirty() {
        fullDaysSyncNeeded = true;
        adminOverwrite = true;
        dirtyFields.addAll(EnumSet.allOf(DirtyField.class));
        for (QueuedReward qr : queuedRewards) {
            pendingEnqueueIds.add(qr.claimId());
        }
        markStateChanged(null);
    }

    /**
     * Merges a freshly loaded remote record into this record using field-level dirty tracking
     * and version checks so local unsaved streak, reward, and playtime updates are never lost.
     */
    public synchronized void applyRemoteSnapshot(PlayerRecord remote) {
        if (remote == null || !uuid.equals(remote.getUuid())) {
            return;
        }
        Snapshot r = remote.snapshot();

        // Always merge authoritative remote playtime base + unsaved local deltas.
        this.dailySeconds.clear();
        this.dailySeconds.putAll(r.dailySeconds());
        for (Map.Entry<LocalDate, Long> delta : this.unsavedDailyDeltas.entrySet()) {
            this.dailySeconds.merge(delta.getKey(), delta.getValue(), Long::sum);
        }

        // Union notifications.
        this.qualificationNotificationsSent.addAll(r.qualificationNotifications());

        // Merge queued rewards: remote base + unsaved pending local enqueues.
        List<QueuedReward> mergedQueued = new ArrayList<>(r.queuedRewards());
        for (QueuedReward localQr : this.queuedRewards) {
            if (this.pendingEnqueueIds.contains(localQr.claimId())
                    && mergedQueued.stream().noneMatch(q -> q.claimId().equals(localQr.claimId()))) {
                mergedQueued.add(localQr);
            }
        }
        this.queuedRewards.clear();
        this.queuedRewards.addAll(mergedQueued);
        if (this.pendingEnqueueIds.isEmpty()) {
            dirtyFields.remove(DirtyField.QUEUED_REWARDS);
        }

        // Reject stale remote state snapshots if our observed persisted version is strictly newer.
        boolean staleRemoteVersion = r.remoteVersion() > 0L
                && this.remoteVersion > 0L
                && r.remoteVersion() < this.remoteVersion;
        if (!staleRemoteVersion) {
            if (r.remoteVersion() > this.remoteVersion) {
                this.remoteVersion = r.remoteVersion();
            }

            if (!dirtyFields.contains(DirtyField.NAME) && !adminOverwrite
                    && r.name() != null && !r.name().isBlank() && !r.name().equals("Unknown")) {
                this.name = r.name();
            }

            boolean remoteDateOlder = this.lastProcessedDate != null
                    && (r.lastProcessedDate() == null || this.lastProcessedDate.isAfter(r.lastProcessedDate()));

            if (!dirtyFields.contains(DirtyField.CURRENT_STREAK) && !adminOverwrite && !remoteDateOlder) {
                this.currentStreak = r.currentStreak();
            }
            if (!dirtyFields.contains(DirtyField.LAST_PROCESSED_DATE) && !adminOverwrite && !remoteDateOlder) {
                this.lastProcessedDate = r.lastProcessedDate();
            }
            if (!dirtyFields.contains(DirtyField.LAST_QUALIFIED_DATE) && !adminOverwrite) {
                if (r.lastQualifiedDate() != null
                        && (this.lastQualifiedDate == null || r.lastQualifiedDate().isAfter(this.lastQualifiedDate))) {
                    this.lastQualifiedDate = r.lastQualifiedDate();
                }
            }
            if (!dirtyFields.contains(DirtyField.PENDING_REWARD) && !adminOverwrite && !remoteDateOlder) {
                this.pendingRewardId = r.pendingRewardId();
                this.rewardAttempted = r.rewardAttempted();
            }

            if (!adminOverwrite) {
                if (dirtyFields.contains(DirtyField.LONGEST_STREAK)) {
                    this.longestStreak = Math.max(this.longestStreak, r.longestStreak());
                } else {
                    this.longestStreak = r.longestStreak();
                }

                if (dirtyFields.contains(DirtyField.TOTAL_QUALIFIED_DAYS)) {
                    this.totalQualifiedDays = Math.max(this.totalQualifiedDays, r.totalQualifiedDays());
                } else {
                    this.totalQualifiedDays = r.totalQualifiedDays();
                }

                if (dirtyFields.contains(DirtyField.COMPLETED_STREAK_CYCLES)) {
                    this.completedStreakCycles = Math.max(this.completedStreakCycles, r.completedStreakCycles());
                } else {
                    this.completedStreakCycles = r.completedStreakCycles();
                }

                if (dirtyFields.contains(DirtyField.TOTAL_STREAK_REWARDS)) {
                    this.totalStreakRewardsClaimed = Math.max(this.totalStreakRewardsClaimed, r.totalStreakRewardsClaimed());
                } else {
                    this.totalStreakRewardsClaimed = r.totalStreakRewardsClaimed();
                }

                if (dirtyFields.contains(DirtyField.TOTAL_REFERRAL_REWARDS)) {
                    this.totalReferralRewardsClaimed = Math.max(this.totalReferralRewardsClaimed, r.totalReferralRewardsClaimed());
                } else {
                    this.totalReferralRewardsClaimed = r.totalReferralRewardsClaimed();
                }

                if (dirtyFields.contains(DirtyField.STREAK_SEASONAL_KEYS)) {
                    this.streakSeasonalKeys = Math.max(this.streakSeasonalKeys, r.streakSeasonalKeys());
                } else {
                    this.streakSeasonalKeys = r.streakSeasonalKeys();
                }

                if (dirtyFields.contains(DirtyField.REFERRAL_SEASONAL_KEYS)) {
                    this.referralSeasonalKeys = Math.max(this.referralSeasonalKeys, r.referralSeasonalKeys());
                } else {
                    this.referralSeasonalKeys = r.referralSeasonalKeys();
                }

                if (dirtyFields.contains(DirtyField.REFERRAL_MILESTONE_FLAG)) {
                    this.referralMilestoneClaimed = this.referralMilestoneClaimed || r.referralMilestoneClaimed();
                } else {
                    this.referralMilestoneClaimed = r.referralMilestoneClaimed();
                }

                if (dirtyFields.contains(DirtyField.CLAIMED_STREAK_MILESTONES)) {
                    if (!cycleResetPending) {
                        this.claimedStreakMilestones.addAll(r.claimedStreakMilestones());
                    }
                } else if (!remoteDateOlder) {
                    this.claimedStreakMilestones.clear();
                    this.claimedStreakMilestones.addAll(r.claimedStreakMilestones());
                }

                if (dirtyFields.contains(DirtyField.CLAIMED_REFERRAL_MILESTONES)) {
                    if (!cycleResetPending) {
                        this.claimedReferralMilestones.addAll(r.claimedReferralMilestones());
                    }
                } else if (!remoteDateOlder) {
                    this.claimedReferralMilestones.clear();
                    this.claimedReferralMilestones.addAll(r.claimedReferralMilestones());
                }
            }
        }

        if (dirtyFields.isEmpty() && unsavedDailyDeltas.isEmpty() && pendingEnqueueIds.isEmpty() && !adminOverwrite) {
            this.fullDaysSyncNeeded = false;
            this.savedStateVersion = this.stateVersion;
            this.savedVersion = this.changeVersion;
        } else {
            // Ensure subsequent save persists local unsaved changes or merged conflict state.
            changeVersion++;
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
            dirtyFields.add(DirtyField.NAME);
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
                dirtyFields.add(DirtyField.QUALIFICATION_NOTIFICATIONS);
                changed = true;
            }
        }

        if (other.currentStreak() > currentStreak
                || (currentStreak == 0 && other.lastProcessedDate() != null && lastProcessedDate == null)) {
            if (other.currentStreak() > currentStreak) {
                currentStreak = other.currentStreak();
                dirtyFields.add(DirtyField.CURRENT_STREAK);
                changed = true;
            }
        }
        if (other.longestStreak() > longestStreak) {
            longestStreak = other.longestStreak();
            dirtyFields.add(DirtyField.LONGEST_STREAK);
            changed = true;
        }
        if (currentStreak > longestStreak) {
            longestStreak = currentStreak;
            dirtyFields.add(DirtyField.LONGEST_STREAK);
            changed = true;
        }
        if (other.totalQualifiedDays() > totalQualifiedDays) {
            totalQualifiedDays = other.totalQualifiedDays();
            dirtyFields.add(DirtyField.TOTAL_QUALIFIED_DAYS);
            changed = true;
        }
        if (other.completedStreakCycles() > completedStreakCycles) {
            completedStreakCycles = other.completedStreakCycles();
            dirtyFields.add(DirtyField.COMPLETED_STREAK_CYCLES);
            changed = true;
        }
        if (other.totalStreakRewardsClaimed() > totalStreakRewardsClaimed) {
            totalStreakRewardsClaimed = other.totalStreakRewardsClaimed();
            dirtyFields.add(DirtyField.TOTAL_STREAK_REWARDS);
            changed = true;
        }
        if (other.totalReferralRewardsClaimed() > totalReferralRewardsClaimed) {
            totalReferralRewardsClaimed = other.totalReferralRewardsClaimed();
            dirtyFields.add(DirtyField.TOTAL_REFERRAL_REWARDS);
            changed = true;
        }
        if (other.lastProcessedDate() != null
                && (lastProcessedDate == null || other.lastProcessedDate().isAfter(lastProcessedDate))) {
            lastProcessedDate = other.lastProcessedDate();
            dirtyFields.add(DirtyField.LAST_PROCESSED_DATE);
            changed = true;
        }
        if (other.lastQualifiedDate() != null
                && (lastQualifiedDate == null || other.lastQualifiedDate().isAfter(lastQualifiedDate))) {
            lastQualifiedDate = other.lastQualifiedDate();
            dirtyFields.add(DirtyField.LAST_QUALIFIED_DATE);
            changed = true;
        }
        if ((pendingRewardId == null || pendingRewardId.isBlank())
                && other.pendingRewardId() != null && !other.pendingRewardId().isBlank()) {
            pendingRewardId = other.pendingRewardId();
            rewardAttempted = rewardAttempted || other.rewardAttempted();
            dirtyFields.add(DirtyField.PENDING_REWARD);
            changed = true;
        }
        if (!referralMilestoneClaimed && other.referralMilestoneClaimed()) {
            referralMilestoneClaimed = true;
            dirtyFields.add(DirtyField.REFERRAL_MILESTONE_FLAG);
            changed = true;
        }
        if (other.streakSeasonalKeys() > streakSeasonalKeys) {
            streakSeasonalKeys = other.streakSeasonalKeys();
            dirtyFields.add(DirtyField.STREAK_SEASONAL_KEYS);
            changed = true;
        }
        if (other.referralSeasonalKeys() > referralSeasonalKeys) {
            referralSeasonalKeys = other.referralSeasonalKeys();
            dirtyFields.add(DirtyField.REFERRAL_SEASONAL_KEYS);
            changed = true;
        }
        if (claimedStreakMilestones.addAll(other.claimedStreakMilestones())) {
            dirtyFields.add(DirtyField.CLAIMED_STREAK_MILESTONES);
            changed = true;
        }
        if (claimedReferralMilestones.addAll(other.claimedReferralMilestones())) {
            dirtyFields.add(DirtyField.CLAIMED_REFERRAL_MILESTONES);
            changed = true;
        }
        for (QueuedReward qr : other.queuedRewards()) {
            boolean exists = queuedRewards.stream().anyMatch(e -> e.claimId().equals(qr.claimId()));
            if (!exists) {
                queuedRewards.add(qr);
                pendingEnqueueIds.add(qr.claimId());
                dirtyFields.add(DirtyField.QUEUED_REWARDS);
                changed = true;
            }
        }

        if (changed) {
            lastModifiedAt = System.currentTimeMillis();
            stateVersion++;
            changeVersion++;
        }
        return changed;
    }

    public synchronized void markSaved(long version) {
        markSaved(version, Map.of(), Set.of(), true, stateVersion, adminOverwrite, dirtyFields);
    }

    public synchronized void markSaved(
            long version,
            Map<LocalDate, Long> savedDeltas,
            Set<String> savedEnqueueIds,
            boolean wasFullDaysSync
    ) {
        markSaved(version, savedDeltas, savedEnqueueIds, wasFullDaysSync, stateVersion, adminOverwrite, dirtyFields);
    }

    public synchronized void markSaved(
            long version,
            Map<LocalDate, Long> savedDeltas,
            Set<String> savedEnqueueIds,
            boolean wasFullDaysSync,
            long savedStateVer,
            boolean wasAdminOverwrite
    ) {
        markSaved(version, savedDeltas, savedEnqueueIds, wasFullDaysSync, savedStateVer, wasAdminOverwrite, Set.of());
    }

    public synchronized void markSaved(
            long version,
            Map<LocalDate, Long> savedDeltas,
            Set<String> savedEnqueueIds,
            boolean wasFullDaysSync,
            long savedStateVer,
            boolean wasAdminOverwrite,
            Set<DirtyField> savedFieldsSnapshot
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
        if (savedStateVer == stateVersion) {
            dirtyFields.clear();
            cycleResetPending = false;
        } else if (savedFieldsSnapshot != null && !savedFieldsSnapshot.isEmpty()) {
            // Only keep dirty if field was mutated after snapshot.
            if (unsavedDailyDeltas.isEmpty() && pendingEnqueueIds.isEmpty() && stateVersion == savedStateVer) {
                dirtyFields.removeAll(savedFieldsSnapshot);
            }
        }
        if (unsavedDailyDeltas.isEmpty() && pendingEnqueueIds.isEmpty() && dirtyFields.isEmpty()) {
            savedVersion = version;
        } else {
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
                savedStateVersion,
                remoteVersion,
                lastModifiedAt,
                Set.copyOf(dirtyFields),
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
            long lastPersistedVersion,
            long remoteVersion,
            long lastModifiedAt,
            Set<DirtyField> dirtyFields,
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
                    false, false, 0L, 0L, 0L, 0L, Set.of(),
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
