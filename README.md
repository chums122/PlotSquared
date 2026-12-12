# PlotSquared for SparkParks Creative

This fork of IntellectualSites PlotSquared targets Paper 26.3 and Java 25.
Core and Bukkit are separate Maven modules. Deploy the packaged Bukkit JAR.

## Building for Paper 26.3

Run `mvn clean verify` at the repository root with JDK 25 and Maven 3.9 or newer.
Install `Bukkit/target/plotsquared-bukkit-7.6.2-SNAPSHOT.jar` alongside WorldEdit or FAWE.
The `original-*` jar contains only the Bukkit adapter.

The build resolves the Paper 26.3 API range. To test a specific API locally, pass
`-Dpaper.version=<version>` to Maven.

## Creative setup

The files below live under `plugins/PlotSquared/config/`. New installations
receive the Creative defaults. Existing world files are preserved.

- `worlds.yml` defines one world named `creative` with 256-block plots,
  7-block roads, a floor at Y 62 and 256 blocks of travel beyond the claim
  boundary. Set `level-name=creative` in `server.properties` and configure
  the generator in `bukkit.yml` before first generation.
- `settings.yml` controls features, limits, backups, UUID services and
  expiry. Automatic expiry and database purging default to off.
- `storage.yml` selects the database. Supply credentials on the server only.

```yaml
# bukkit.yml
worlds:
  creative:
    generator: PlotSquared
```

CreativeManager handles `/plot` and `/plots` by default. For standalone
operation set `enabled-components.commands` to `true` and restart.
Keep plot dimensions and the generator consistent with any existing builds.

## Plot storage

Configure `plugins/PlotSquared/config/storage.yml` before enabling plot worlds.
The Bukkit jar includes HikariCP and both JDBC drivers. Use a dedicated database or a unique table prefix in a shared database.
Grant access to create tables, indexes and foreign keys.
New configurations default to PostgreSQL. Replace the example password.

```yaml
type: postgresql
prefix: "ps_"
pool-size: 4

postgresql:
  host: 127.0.0.1
  port: 6432
  database: plot_db
  user: plots
  password: "change-me"
  properties: []

mysql:
  host: 127.0.0.1
  port: 3306
  database: plot_db
  user: plots
  password: "change-me"
  properties: []
```

For PgBouncer, set the PostgreSQL host, port and database to the pooler's
endpoint and database alias. Session and transaction pooling are supported.
Statement pooling cannot run multi-statement transactions. The driver uses
`prepareThreshold=0` so PgBouncer does not need named prepared statement
tracking. Keep the same default schema across backends. For direct PostgreSQL
the usual port is 5432. The pool size limits client connections per server.
Use JDBC properties such as `sslmode=verify-full` with a trusted certificate
for remote PostgreSQL connections.

Set `type: mysql` to use MySQL. Existing configs with `mysql.use: true` and no
type still select MySQL. Retain the existing table prefix. Back up before
upgrading. Startup adds a unique index on world and plot coordinates to older
MySQL tables. Resolve any duplicate claims before retrying a failed upgrade.
Prefixes may contain up to 40 ASCII letters, digits and underscores.

SQLite plot storage and the local UUID cache have been removed. Old files are
left untouched. An empty target database has no recorded owners.

The console command `/plot database [area] <postgresql | mysql> [prefix]` copies
loaded plots to a different configured backend or prefix. Credentials stay in
the configuration. Run with edits paused and use an empty target. This copies
plot data only, excluding clusters and player metadata. The active database
does not change until you edit the configuration and restart.

The `claim` and `auto` commands commit all plots in a request together.
With persistent metadata enabled, the same transaction spends any required
plot grants. A conflicting claim or insufficient balance rolls back the batch.

### Database integration tests

Run `mvn -pl Core -Dtest=PlotDatabaseIT test` against an isolated test database.
Set `PLOT_DB_TYPE`, `PLOT_DB_HOST`, `PLOT_DB_PORT`, `PLOT_DB_NAME`, `PLOT_DB_USER`
and `PLOT_DB_PASSWORD`. The test creates and drops tables with a random prefix.

## Scope of this fork

Paper manages plot worlds directly. Use a shared plot world such as `creative` with
`worlds.yml`. Per-plot worlds and Multiverse integration are removed. Plot templates,
local schematics, backups, PlaceholderAPI and LuckPerms remain available.
Remote schematic commands, diagnostic uploads, update checks, metrics, the PlotMe
alias, MVdWPlaceholderAPI and EssentialsX UUID lookups are removed.

Paper listeners follow the events setting and individual Paper options. With the
chunk processor enabled, set either `max-entities` or `max-tiles` to `-1` to skip
that limit independently.

## Ownership and auto-trim

Both `enabled-components.chunk-processor` and `chunk-processor.auto-trim`
default to true. Auto-trim skips saving eligible unclaimed chunks on unload.
It does not delete claims. Claimed chunks and partial-area boundaries keep
normal chunk saving.

On startup, check the storage-ready message, then the verified ownership count
for each plot area. Compare it with the expected claim count and check a known
plot with `/plot info` before reopening an existing world to builders.
A failed database load aborts startup. A disabled database, an unverified
area or zero loaded claims keeps normal chunk saving enabled. On a fresh
world, make a claim and restart to enable trimming after verification.
An unexpected zero count warrants checking the host, database, prefix and
world name. This guard cannot detect a different nonempty database with
valid records. Keep world and database backups together.

### Manual trimming

Back up the world first. Run `/plot trim <world> [true|false]` from the console
with `plots.admin` during maintenance. Keep players out until the job finishes.
It requires a verified, nonempty square plot area. By default it regenerates
unclaimed chunks in wholly unowned regions. Pass `true` to include unclaimed
chunks in regions that also contain claims. Regeneration runs in batches and
can take time. It leaves the region files in place.

## Administrative commands

| Command | Permission | Effect |
| --- | --- | --- |
| `/plot debug` | `plots.admin` | Show diagnostics. Options include `player`, `uuids`, `debug-players` and `entitytypes`. |
| `/plot toggle debug` | `plots.toggle.debug` | Toggle personal debug output. |
| `/plot debugroadregen plot` or `region [height]` | `plots.debugroadregen` | Regenerate local roads. |
| `/plot regenallroads <world> [height]` | `plots.regenallroads` | Schedule world-wide road regeneration from the console. |
| `/plot debugexec <action>` | `plots.admin` | Run administrative operations described below. |

- `analyze` inspects the current plot. `calibrate-analysis <percent>` accepts
  1–99 and needs at least three rated plots. It saves the calculated weights
  and threshold under `auto-clear.auto-calibrated` in `settings.yml`.
  Review those values before enabling automatic expiry.
- `remove-flag <flag>` targets all loaded plot worlds. It requires
  `plots.confirm` and an explicit `/plot confirm` within the configured
  timeout (20 seconds by default). Admin access is checked again at execution.
  Invalid and internal flags are rejected. Removal events can veto changes.
- `start-expire` and `stop-expire` control the expiry worker.
  `start-rgar <world>` and `stop-rgar` control road regeneration.

## Player identity

In online mode the local cache is checked first, followed by LuckPerms when
available, cached Bukkit and Paper profiles, then Mojang for unresolved
players. Disabling on-demand Mojang requests leaves background lookups enabled.
Avoid changing UUID mode on an existing server.

## License

This fork retains the upstream GPL license. See [LICENSE](LICENSE).
