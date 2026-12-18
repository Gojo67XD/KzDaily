# KzDailyRewards

Daily active playtime tracker, multi-day streak cycle rewards, referral milestone rewards, and **BMCGuilds** multiplier & guild-reward system built natively for **Canvas (`26.3`)**.

> **Full Documentation:** See [DOCUMENTATION.md](../DOCUMENTATION.md) for complete command tables, all placeholders, LuckPerms contexts, and migration details.

---

## Features

- **Pure Canvas Thread Safety (`canvas-supported: true`):** Runs player session checks on `EntityScheduler`, database I/O and date rollovers on `AsyncScheduler`, and command/broadcast dispatch on `GlobalRegionScheduler`. Zero `org.bukkit.Bukkit` static or legacy `BukkitScheduler` usage.
- **Wall-Clock Active Playtime & Exclusions:**
  - Counts real epoch seconds split accurately across midnight in any configured timezone.
  - Supports `required-daily-seconds` overrides (under 1 minute) and `afk-timeout-seconds` down to `0` (`0` = no AFK pause).
  - Resets AFK on X/Y/Z movement, block break/place, interaction, or chat (not camera rotation), with `kzdailyrewards.bypass.afk` (`default: false`) to exempt VIP/staff accounts cleanly.
  - Case-sensitive `tracking.excluded-worlds` and `tracking.excluded-gamemodes`.
- **Cycle Resets with Cumulative Lifetime Totals:**
  - `streak-rewards` and `referral-rewards` (`rewards.yml`) automatically reset cycle progress upon reaching the highest configured milestone (`cycle-days: 0` / `cycle-referrals: 0`), while retaining `total_qualified_days`, `completed_cycles`, `total_streak_rewards`, `total_referral_rewards`, and `streak_keys` / `referral_keys`.
- **BMCGuilds MySQL Integration (Keyed by `guild_id`):**
  - Toggleable via `integrations.guilds.enabled` in `config.yml`.
  - Queries `BMCGuilds` repositories asynchronously by unique `guild_id` (safe across duplicate guild names) with a 10s non-blocking cache for PAPI & LuckPerms.
  - Guild size tiers, role bonuses (`OWNER`, `OFFICER`, `MEMBER`), online-mate bonuses, `{scaled:N}` numeric scaling, and chance-based bonus rolls (`{bonus_rolls}`, `{total_rolls}`).
  - Dedicated `rewards_guilds.yml` for daily guild goals, guild streaks, and one-time size milestones.
- **Console-Clean, Persistent Delivery State Machine:**
  - Native `items:` (`"DIAMOND:{scaled:2}"`), Vault `money:` (keyed with idempotency keys), and arbitrary custom commands (`pcrates`, `nexo give`, LuckPerms, etc.) are persisted in `<prefix>deliveries` + `<prefix>delivery_actions`.
  - Per-action tracking ensures a partially failed reward retries **only unfinished actions** with bounded exponential backoff, permanent vs. temporary failure classification, and crash-safe lease recovery on startup and periodically. (Note: arbitrary third-party console commands have an unavoidable crash window between `dispatchCommand` returning and DB commit.)
  - `known-players-only: true` skips cross-server guild UUIDs who have never played on this server; `require-online: true` pauses offline deliveries cleanly until login without losing progress.
  - `only-highest-tier-per-check: true` prevents bulk initial scans from firing every lower size tier at once.
- **Per-Recipient & Global Action Guild Distribution Accounting:**
  - Guild distributions snapshot eligible recipients into `<prefix>guild_distributions`, `<prefix>guild_distribution_recipients`, and `<prefix>guild_distribution_actions`, guaranteeing `totalRewardsGranted` only increments once full completion is reached.
- **Seven Storage Backends, Fenced Leases & Multi-Server Proxy Sync (`database.active-db`, `network:`):** `sqlite` (WAL, single-host atomic), `mysql`, `mariadb`, `postgresql` (`DISTRIBUTED_ATOMIC`), `mongodb`, `clickhouse` (`UNSUPPORTED_MULTI_SERVER` — rejects `network.multi-server: true` without fake in-memory fallback), and `yaml` (`SINGLE_PROCESS_ONLY`). Includes versioned schema migrations (`schema_version = 2`), version-aware `PlayerRecord` / `GuildRecord` dirty-field merge protection, fenced recoverable rollover leases, and configurable claim-lock retention cleanup (`storage.claim-locks`).
- **Hardened Discord Webhooks (`discord.webhook.*` / `discord.*`):** Strictly enforces `https://` URLs, redacts webhook tokens from logs/exceptions, sends asynchronously with configurable timeout, bounded exponential backoff retries (ignoring permanent 4xx errors), `@`-mention sanitization, and clean executor shutdown.

---

## Configuration Files

- **`config.yml`**: Timezone, daily active requirements, AFK timeout, `tracking` exclusions/tick rate, `processing` intervals & silent dispatch toggle, `integrations.guilds.enabled`, notifications, and `database` settings.
- **`rewards.yml`**: `guild-multipliers` tiers/role bonuses/chance settings, `streak-rewards.days`, and `referral-rewards.milestones` (each supporting `items`, `money`, `commands`, `bonus-commands`, `apply-guild-multiplier`, `bonus-chance-multiplier`, `require-online`, `count-as-seasonal-key`, `message`, `broadcast`).
- **`rewards_guilds.yml`**: `settings` (`known-players-only`, `min-membership-hours`, `recipient-mode`), `daily-goal`, `guild-streak-rewards`, and `size-milestones` (`only-highest-tier-per-check`).

---

## Commands & Permissions

Wildcards: `kzdailyrewards.all` -> `kzdailyrewards.user` + `kzdailyrewards.admin`.
Special bypass node (excluded from wildcards): `kzdailyrewards.bypass.afk` (`default: false`).
Player stats/lookup commands (`/daily streak [player]`, `/daily claim`, `/daily refer [player]`, `/daily guild`) and `/dailyadmin` lookups/mutations execute asynchronously via `AsyncScheduler` for cross-server proxy accuracy.

### Player (`/daily` — aliases: `kzdailyrewards`, `kzdaily`, `kzrewards`, `dailytime`, `streak`)
| Command | Permission | Default |
| :--- | :--- | :--- |
| `/daily [time]` | `kzdailyrewards.command.time` | `true` |
| `/daily streak` | `kzdailyrewards.command.streak` | `true` |
| `/daily streak <player>` | `kzdailyrewards.command.streak.others` | `op` |
| `/daily rewards` | `kzdailyrewards.command.rewards` | `true` |
| `/daily claim` | `kzdailyrewards.command.claim` | `true` |
| `/daily refer` | `kzdailyrewards.command.refer` | `true` |
| `/daily refer <player>` | `kzdailyrewards.command.refer.others` | `op` |
| `/daily guild` | `kzdailyrewards.command.guild` | `true` |
| `/daily guild <player>` | `kzdailyrewards.command.guild.others` | `op` |
| `/daily info` | `kzdailyrewards.command.info` | `true` |
| `/daily version` | `kzdailyrewards.command.version` | `true` |
| `/daily help` | `kzdailyrewards.command.help` | `true` |

### Admin (`/dailyadmin` — aliases: `kzdailyrewardsadmin`, `kzrewardsadmin`, `kzdailyadmin`)
| Command | Permission | Default |
| :--- | :--- | :--- |
| `/dailyadmin stats <player>` | `kzdailyrewards.command.admin.stats` | `op` |
| `/dailyadmin debugtime <player> <yyyy-mm-dd>` | `kzdailyrewards.command.admin.debugtime` | `op` |
| `/dailyadmin pending` | `kzdailyrewards.command.admin.pending` | `op` |
| `/dailyadmin resolve <player>` | `kzdailyrewards.command.admin.resolve` | `op` |
| `/dailyadmin setstreak\|addstreak <player> <days>` | `kzdailyrewards.command.admin.setstreak` / `.addstreak` | `op` |
| `/dailyadmin resetstreak <player>` | `kzdailyrewards.command.admin.resetstreak` | `op` |
| `/dailyadmin addtime <player> <minutes>` | `kzdailyrewards.command.admin.addtime` | `op` |
| `/dailyadmin givereward <player> <day>` | `kzdailyrewards.command.admin.givereward` | `op` |
| `/dailyadmin delivery <id\|retry <id>\|cancel <id> [reason]>` | `kzdailyrewards.command.admin.delivery` | `op` |
| `/dailyadmin queue status` | `kzdailyrewards.command.admin.queue` | `op` |
| `/dailyadmin guild <info\|status\|rollover\|setstreak\|resetstreak\|checksize>` | `kzdailyrewards.command.admin.guild` | `op` |
| `/dailyadmin process` | `kzdailyrewards.command.admin.process` | `op` |
| `/dailyadmin reload` | `kzdailyrewards.command.admin.reload` | `op` |

---

## PlaceholderAPI & LuckPerms

Registered under `%kzdailyrewards_*%`, `%kzdaily_*%`, and `%kzrewards_*%`:
- **Playtime:** `time`, `time_formatted`, `time_seconds`, `time_minutes`, `session_time`, `session_seconds`, `required_seconds`, `required_minutes`, `remaining_seconds`, `remaining_minutes`, `progress_percent`, `qualify`, `qualified`, `afk`, `afk_bypass`, `total_days_tracked`, `timezone`
- **Streaks & Lifetime Totals:** `streak`, `saved_streak`, `longest_streak`, `total_qualified_days`, `completed_cycles`, `streak_cycles`, `last_qualified_date`, `streak_keys`, `referral_keys`, `total_keys`, `total_streak_rewards`, `total_referral_rewards`, `total_rewards_claimed`, `cycle_target`, `cycle_progress_percent`, `next_reward_day`, `days_until_reward`, `next_reward_name`, `queued_rewards`, `claimed_milestones`, `streak_rank`, `top_streak_name_<n>`, `top_streak_days_<n>`
- **Referrals:** `referral_cycle_progress`, `referral_cycle_target`, `referral_total`, `referral_cycles`
- **Guilds:** `guild_id`, `guild_name`, `guild_status`, `guild_role`, `guild_size`, `guild_online`, `guild_multiplier`, `guild_multiplier_percent`, `guild_bonus_percent`, `guild_bonus_chance`, `guild_streak`, `guild_longest_streak`, `guild_total_qualified_days`, `guild_completed_cycles`, `guild_daily_qualified`, `guild_daily_goal`, `guild_daily_qualified_status`, `guild_next_streak_day`, `guild_next_size_milestone`, `top_guild_streak_name_<n>`, `top_guild_streak_id_<n>`, `top_guild_streak_days_<n>`

**LuckPerms Contexts:**
- `kzdailyrewards:qualified_today` (`true`/`false`)
- `kzdailyrewards:afk` (`true`/`false`)
- `kzdailyrewards:afk_bypass` (`true`/`false`)
- `kzdailyrewards:streak_tier` (`0`, `1+`, `3+`, `7+`, `14+`, `30+`)
- `kzdailyrewards:in_guild` (`true`/`false`)
- `kzdailyrewards:guild_multiplier_tier` (`1.0x`, `1.25x+`, `1.5x+`, `2.0x+`, `2.5x+`)
- `kzdailyrewards:guild_streak_active` (`true`/`false`)

---

## Building

Requires Java 25 and sibling `../KibbelsReferals/build/libs/*.jar` + `../guild plugin/BMCGuilds-2.4.8.jar`:

```powershell
.\gradlew.bat clean build --no-daemon
```
