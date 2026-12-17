package com.kzdailyrewards.model;

import java.time.LocalDate;
import java.util.Set;
import java.util.TreeSet;

/**
 * Persistent state for a single guild keyed strictly by BMCGuilds unique guild_id.
 */
public final class GuildRecord {

    private final long guildId;
    private String name = "";
    private int currentStreak;
    private int longestStreak;
    private int totalQualifiedDays;
    private int completedStreakCycles;
    private LocalDate lastProcessedDate;
    private LocalDate lastQualifiedDate;
    private int lastQualifiedMembers;
    private int totalRewardsGranted;
    private final Set<Integer> claimedStreakMilestones = new TreeSet<>();
    private final Set<Integer> claimedSizeMilestones = new TreeSet<>();

    private long changeVersion;
    private long savedVersion;
    private boolean adminOverwrite;

    public GuildRecord(long guildId, String name) {
        this.guildId = guildId;
        this.name = name == null ? "" : name;
    }

    public long getGuildId() {
        return guildId;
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

    public synchronized int getCurrentStreak() {
        return currentStreak;
    }

    public synchronized void setCurrentStreak(int currentStreak) {
        int clamped = Math.max(0, currentStreak);
        if (clamped != this.currentStreak) {
            this.currentStreak = clamped;
            changeVersion++;
        }
    }

    public synchronized int getLongestStreak() {
        return longestStreak;
    }

    public synchronized void setLongestStreak(int longestStreak) {
        int clamped = Math.max(0, longestStreak);
        if (clamped != this.longestStreak) {
            this.longestStreak = clamped;
            changeVersion++;
        }
    }

    public synchronized int getTotalQualifiedDays() {
        return totalQualifiedDays;
    }

    public synchronized void incrementTotalQualifiedDays() {
        this.totalQualifiedDays++;
        changeVersion++;
    }

    public synchronized int getCompletedStreakCycles() {
        return completedStreakCycles;
    }

    public synchronized void incrementCompletedStreakCycles() {
        this.completedStreakCycles++;
        changeVersion++;
    }

    public synchronized LocalDate getLastProcessedDate() {
        return lastProcessedDate;
    }

    public synchronized void setLastProcessedDate(LocalDate lastProcessedDate) {
        if (lastProcessedDate == null ? this.lastProcessedDate != null : !lastProcessedDate.equals(this.lastProcessedDate)) {
            this.lastProcessedDate = lastProcessedDate;
            changeVersion++;
        }
    }

    public synchronized LocalDate getLastQualifiedDate() {
        return lastQualifiedDate;
    }

    public synchronized void setLastQualifiedDate(LocalDate lastQualifiedDate) {
        if (lastQualifiedDate == null ? this.lastQualifiedDate != null : !lastQualifiedDate.equals(this.lastQualifiedDate)) {
            this.lastQualifiedDate = lastQualifiedDate;
            changeVersion++;
        }
    }

    public synchronized int getLastQualifiedMembers() {
        return lastQualifiedMembers;
    }

    public synchronized void setLastQualifiedMembers(int lastQualifiedMembers) {
        int clamped = Math.max(0, lastQualifiedMembers);
        if (clamped != this.lastQualifiedMembers) {
            this.lastQualifiedMembers = clamped;
            changeVersion++;
        }
    }

    public synchronized int getTotalRewardsGranted() {
        return totalRewardsGranted;
    }

    public synchronized void incrementRewardsGranted() {
        this.totalRewardsGranted++;
        changeVersion++;
    }

    public synchronized boolean hasClaimedStreakMilestone(int day) {
        return claimedStreakMilestones.contains(day);
    }

    public synchronized boolean markStreakMilestoneClaimed(int day) {
        if (claimedStreakMilestones.add(day)) {
            changeVersion++;
            return true;
        }
        return false;
    }

    public synchronized void clearClaimedStreakMilestones() {
        if (!claimedStreakMilestones.isEmpty()) {
            claimedStreakMilestones.clear();
            changeVersion++;
        }
    }

    public synchronized Set<Integer> getClaimedStreakMilestones() {
        return Set.copyOf(claimedStreakMilestones);
    }

    public synchronized boolean hasClaimedSizeMilestone(int members) {
        return claimedSizeMilestones.contains(members);
    }

    public synchronized boolean markSizeMilestoneClaimed(int members) {
        if (claimedSizeMilestones.add(members)) {
            changeVersion++;
            return true;
        }
        return false;
    }

    public synchronized Set<Integer> getClaimedSizeMilestones() {
        return Set.copyOf(claimedSizeMilestones);
    }

    public synchronized void loadFields(
            String name,
            int currentStreak,
            int longestStreak,
            LocalDate lastProcessedDate,
            LocalDate lastQualifiedDate,
            int lastQualifiedMembers,
            int totalRewardsGranted,
            Set<Integer> claimedStreak,
            Set<Integer> claimedSize
    ) {
        if (name != null && !name.isBlank()) {
            this.name = name;
        }
        this.currentStreak = Math.max(0, currentStreak);
        this.longestStreak = Math.max(this.currentStreak, longestStreak);
        this.lastProcessedDate = lastProcessedDate;
        this.lastQualifiedDate = lastQualifiedDate;
        this.lastQualifiedMembers = Math.max(0, lastQualifiedMembers);
        this.totalRewardsGranted = Math.max(0, totalRewardsGranted);
        this.claimedStreakMilestones.clear();
        if (claimedStreak != null) {
            this.claimedStreakMilestones.addAll(claimedStreak);
        }
        this.claimedSizeMilestones.clear();
        if (claimedSize != null) {
            this.claimedSizeMilestones.addAll(claimedSize);
        }
    }

    public synchronized void loadTotals(int totalQualifiedDays, int completedStreakCycles) {
        this.totalQualifiedDays = Math.max(0, totalQualifiedDays);
        this.completedStreakCycles = Math.max(0, completedStreakCycles);
    }

    public synchronized boolean isDirty() {
        return changeVersion != savedVersion;
    }

    public synchronized void markDirty() {
        changeVersion++;
    }

    public synchronized void markAdminOverwrite() {
        this.adminOverwrite = true;
        changeVersion++;
    }

    /**
     * Replaces DB-backed fields from a freshly loaded remote GuildRecord.
     */
    public synchronized void applyRemoteSnapshot(GuildRecord remote) {
        if (remote == null || guildId != remote.getGuildId()) {
            return;
        }
        Snapshot other = remote.snapshot();
        if (other.name() != null && !other.name().isBlank()) {
            this.name = other.name();
        }
        this.currentStreak = other.currentStreak();
        this.longestStreak = other.longestStreak();
        this.totalQualifiedDays = other.totalQualifiedDays();
        this.completedStreakCycles = other.completedStreakCycles();
        this.lastProcessedDate = other.lastProcessedDate();
        this.lastQualifiedDate = other.lastQualifiedDate();
        this.lastQualifiedMembers = other.lastQualifiedMembers();
        this.totalRewardsGranted = other.totalRewardsGranted();
        this.claimedStreakMilestones.clear();
        this.claimedStreakMilestones.addAll(other.claimedStreakMilestones());
        this.claimedSizeMilestones.clear();
        this.claimedSizeMilestones.addAll(other.claimedSizeMilestones());
        this.adminOverwrite = false;
        this.savedVersion = this.changeVersion;
    }

    /**
     * Non-destructively merges a legacy GuildRecord into this record.
     */
    public synchronized boolean mergeFrom(GuildRecord legacy) {
        if (legacy == null || guildId != legacy.getGuildId()) {
            return false;
        }
        Snapshot other = legacy.snapshot();
        boolean changed = false;

        if ((name == null || name.isBlank()) && other.name() != null && !other.name().isBlank()) {
            name = other.name();
            changed = true;
        }
        if (other.currentStreak() > currentStreak) {
            currentStreak = other.currentStreak();
            changed = true;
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
        if (other.lastQualifiedMembers() > lastQualifiedMembers) {
            lastQualifiedMembers = other.lastQualifiedMembers();
            changed = true;
        }
        if (other.totalRewardsGranted() > totalRewardsGranted) {
            totalRewardsGranted = other.totalRewardsGranted();
            changed = true;
        }
        if (claimedStreakMilestones.addAll(other.claimedStreakMilestones())) {
            changed = true;
        }
        if (claimedSizeMilestones.addAll(other.claimedSizeMilestones())) {
            changed = true;
        }

        if (changed) {
            changeVersion++;
        }
        return changed;
    }

    public synchronized void markSaved(long version) {
        markSaved(version, adminOverwrite);
    }

    public synchronized void markSaved(long version, boolean wasAdminOverwrite) {
        if (wasAdminOverwrite && version == changeVersion) {
            adminOverwrite = false;
        }
        savedVersion = version;
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(
                guildId,
                name,
                currentStreak,
                longestStreak,
                totalQualifiedDays,
                completedStreakCycles,
                lastProcessedDate,
                lastQualifiedDate,
                lastQualifiedMembers,
                totalRewardsGranted,
                Set.copyOf(claimedStreakMilestones),
                Set.copyOf(claimedSizeMilestones),
                adminOverwrite,
                changeVersion
        );
    }

    public record Snapshot(
            long guildId,
            String name,
            int currentStreak,
            int longestStreak,
            int totalQualifiedDays,
            int completedStreakCycles,
            LocalDate lastProcessedDate,
            LocalDate lastQualifiedDate,
            int lastQualifiedMembers,
            int totalRewardsGranted,
            Set<Integer> claimedStreakMilestones,
            Set<Integer> claimedSizeMilestones,
            boolean adminOverwrite,
            long version
    ) {
    }
}
