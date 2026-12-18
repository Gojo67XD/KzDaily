package com.kzdailyrewards.model;

import java.time.LocalDate;
import java.util.EnumSet;
import java.util.Set;
import java.util.TreeSet;

/**
 * Persistent state for a single guild keyed strictly by BMCGuilds unique guild_id.
 */
public final class GuildRecord {

    public enum DirtyField {
        NAME,
        CURRENT_STREAK,
        LONGEST_STREAK,
        TOTAL_QUALIFIED_DAYS,
        COMPLETED_STREAK_CYCLES,
        LAST_PROCESSED_DATE,
        LAST_QUALIFIED_DATE,
        LAST_QUALIFIED_MEMBERS,
        TOTAL_REWARDS_GRANTED,
        CLAIMED_STREAK_MILESTONES,
        CLAIMED_SIZE_MILESTONES
    }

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
    private final EnumSet<DirtyField> dirtyFields = EnumSet.noneOf(DirtyField.class);

    private long changeVersion;
    private long savedVersion;
    private long remoteVersion;
    private long lastFencingToken;
    private boolean cycleResetPending;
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
            dirtyFields.add(DirtyField.NAME);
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
            dirtyFields.add(DirtyField.CURRENT_STREAK);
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
            dirtyFields.add(DirtyField.LONGEST_STREAK);
            changeVersion++;
        }
    }

    public synchronized int getTotalQualifiedDays() {
        return totalQualifiedDays;
    }

    public synchronized void incrementTotalQualifiedDays() {
        this.totalQualifiedDays++;
        dirtyFields.add(DirtyField.TOTAL_QUALIFIED_DAYS);
        changeVersion++;
    }

    public synchronized int getCompletedStreakCycles() {
        return completedStreakCycles;
    }

    public synchronized void incrementCompletedStreakCycles() {
        this.completedStreakCycles++;
        dirtyFields.add(DirtyField.COMPLETED_STREAK_CYCLES);
        changeVersion++;
    }

    public synchronized LocalDate getLastProcessedDate() {
        return lastProcessedDate;
    }

    public synchronized void setLastProcessedDate(LocalDate lastProcessedDate) {
        if (lastProcessedDate == null ? this.lastProcessedDate != null : !lastProcessedDate.equals(this.lastProcessedDate)) {
            this.lastProcessedDate = lastProcessedDate;
            dirtyFields.add(DirtyField.LAST_PROCESSED_DATE);
            changeVersion++;
        }
    }

    public synchronized LocalDate getLastQualifiedDate() {
        return lastQualifiedDate;
    }

    public synchronized void setLastQualifiedDate(LocalDate lastQualifiedDate) {
        if (lastQualifiedDate == null ? this.lastQualifiedDate != null : !lastQualifiedDate.equals(this.lastQualifiedDate)) {
            this.lastQualifiedDate = lastQualifiedDate;
            dirtyFields.add(DirtyField.LAST_QUALIFIED_DATE);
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
            dirtyFields.add(DirtyField.LAST_QUALIFIED_MEMBERS);
            changeVersion++;
        }
    }

    public synchronized int getTotalRewardsGranted() {
        return totalRewardsGranted;
    }

    public synchronized void incrementRewardsGranted() {
        this.totalRewardsGranted++;
        dirtyFields.add(DirtyField.TOTAL_REWARDS_GRANTED);
        changeVersion++;
    }

    public synchronized boolean hasClaimedStreakMilestone(int day) {
        return claimedStreakMilestones.contains(day);
    }

    public synchronized boolean markStreakMilestoneClaimed(int day) {
        if (claimedStreakMilestones.add(day)) {
            dirtyFields.add(DirtyField.CLAIMED_STREAK_MILESTONES);
            changeVersion++;
            return true;
        }
        return false;
    }

    public synchronized void clearClaimedStreakMilestones() {
        if (!claimedStreakMilestones.isEmpty()) {
            claimedStreakMilestones.clear();
            cycleResetPending = true;
            dirtyFields.add(DirtyField.CLAIMED_STREAK_MILESTONES);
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
            dirtyFields.add(DirtyField.CLAIMED_SIZE_MILESTONES);
            changeVersion++;
            return true;
        }
        return false;
    }

    public synchronized Set<Integer> getClaimedSizeMilestones() {
        return Set.copyOf(claimedSizeMilestones);
    }

    public synchronized long getRemoteVersion() {
        return remoteVersion;
    }

    public synchronized void setRemoteVersion(long remoteVersion) {
        this.remoteVersion = Math.max(this.remoteVersion, remoteVersion);
    }

    public synchronized long getLastFencingToken() {
        return lastFencingToken;
    }

    public synchronized void setLastFencingToken(long lastFencingToken) {
        this.lastFencingToken = Math.max(this.lastFencingToken, lastFencingToken);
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
        dirtyFields.addAll(EnumSet.allOf(DirtyField.class));
        changeVersion++;
    }

    public synchronized void markAdminOverwrite() {
        this.adminOverwrite = true;
        dirtyFields.addAll(EnumSet.allOf(DirtyField.class));
        changeVersion++;
    }

    /**
     * Merges a freshly loaded remote GuildRecord while protecting unsaved local changes.
     */
    public synchronized void applyRemoteSnapshot(GuildRecord remote) {
        if (remote == null || guildId != remote.getGuildId()) {
            return;
        }
        Snapshot other = remote.snapshot();
        boolean stale = other.remoteVersion() > 0L && this.remoteVersion > 0L && other.remoteVersion() < this.remoteVersion;
        if (!stale) {
            this.remoteVersion = Math.max(this.remoteVersion, other.remoteVersion());
            this.lastFencingToken = Math.max(this.lastFencingToken, other.lastFencingToken());

            if (!dirtyFields.contains(DirtyField.NAME) && !adminOverwrite
                    && other.name() != null && !other.name().isBlank()) {
                this.name = other.name();
            }
            boolean remoteOlder = this.lastProcessedDate != null
                    && (other.lastProcessedDate() == null || this.lastProcessedDate.isAfter(other.lastProcessedDate()));

            if (!dirtyFields.contains(DirtyField.CURRENT_STREAK) && !adminOverwrite && !remoteOlder) {
                this.currentStreak = other.currentStreak();
            }
            if (!dirtyFields.contains(DirtyField.LAST_PROCESSED_DATE) && !adminOverwrite && !remoteOlder) {
                this.lastProcessedDate = other.lastProcessedDate();
            }
            if (!dirtyFields.contains(DirtyField.LAST_QUALIFIED_MEMBERS) && !adminOverwrite && !remoteOlder) {
                this.lastQualifiedMembers = other.lastQualifiedMembers();
            }
            if (!dirtyFields.contains(DirtyField.LAST_QUALIFIED_DATE) && !adminOverwrite) {
                if (other.lastQualifiedDate() != null
                        && (this.lastQualifiedDate == null || other.lastQualifiedDate().isAfter(this.lastQualifiedDate))) {
                    this.lastQualifiedDate = other.lastQualifiedDate();
                }
            }
            if (!adminOverwrite) {
                this.longestStreak = dirtyFields.contains(DirtyField.LONGEST_STREAK)
                        ? Math.max(this.longestStreak, other.longestStreak())
                        : other.longestStreak();
                this.totalQualifiedDays = dirtyFields.contains(DirtyField.TOTAL_QUALIFIED_DAYS)
                        ? Math.max(this.totalQualifiedDays, other.totalQualifiedDays())
                        : other.totalQualifiedDays();
                this.completedStreakCycles = dirtyFields.contains(DirtyField.COMPLETED_STREAK_CYCLES)
                        ? Math.max(this.completedStreakCycles, other.completedStreakCycles())
                        : other.completedStreakCycles();
                this.totalRewardsGranted = dirtyFields.contains(DirtyField.TOTAL_REWARDS_GRANTED)
                        ? Math.max(this.totalRewardsGranted, other.totalRewardsGranted())
                        : other.totalRewardsGranted();

                if (dirtyFields.contains(DirtyField.CLAIMED_STREAK_MILESTONES)) {
                    if (!cycleResetPending) {
                        this.claimedStreakMilestones.addAll(other.claimedStreakMilestones());
                    }
                } else if (!remoteOlder) {
                    this.claimedStreakMilestones.clear();
                    this.claimedStreakMilestones.addAll(other.claimedStreakMilestones());
                }

                if (dirtyFields.contains(DirtyField.CLAIMED_SIZE_MILESTONES)) {
                    this.claimedSizeMilestones.addAll(other.claimedSizeMilestones());
                } else {
                    this.claimedSizeMilestones.clear();
                    this.claimedSizeMilestones.addAll(other.claimedSizeMilestones());
                }
            }
        }

        if (dirtyFields.isEmpty() && !adminOverwrite) {
            this.savedVersion = this.changeVersion;
        } else {
            changeVersion++;
        }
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
            dirtyFields.add(DirtyField.NAME);
            changed = true;
        }
        if (other.currentStreak() > currentStreak) {
            currentStreak = other.currentStreak();
            dirtyFields.add(DirtyField.CURRENT_STREAK);
            changed = true;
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
        if (other.lastQualifiedMembers() > lastQualifiedMembers) {
            lastQualifiedMembers = other.lastQualifiedMembers();
            dirtyFields.add(DirtyField.LAST_QUALIFIED_MEMBERS);
            changed = true;
        }
        if (other.totalRewardsGranted() > totalRewardsGranted) {
            totalRewardsGranted = other.totalRewardsGranted();
            dirtyFields.add(DirtyField.TOTAL_REWARDS_GRANTED);
            changed = true;
        }
        if (claimedStreakMilestones.addAll(other.claimedStreakMilestones())) {
            dirtyFields.add(DirtyField.CLAIMED_STREAK_MILESTONES);
            changed = true;
        }
        if (claimedSizeMilestones.addAll(other.claimedSizeMilestones())) {
            dirtyFields.add(DirtyField.CLAIMED_SIZE_MILESTONES);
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
        if (version == changeVersion) {
            dirtyFields.clear();
            cycleResetPending = false;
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
                remoteVersion,
                lastFencingToken,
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
            long remoteVersion,
            long lastFencingToken,
            boolean adminOverwrite,
            long version
    ) {
        public Snapshot(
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
            this(
                    guildId, name, currentStreak, longestStreak, totalQualifiedDays, completedStreakCycles,
                    lastProcessedDate, lastQualifiedDate, lastQualifiedMembers, totalRewardsGranted,
                    claimedStreakMilestones, claimedSizeMilestones, 0L, 0L, adminOverwrite, version
            );
        }
    }
}
