<img src="assets/icon.png" align="right" width="120" alt="TickScope icon">

# TickScope — Minecraft monitoring for Prometheus and Grafana

[![latest release](https://img.shields.io/github/v/release/gzimbric/TickScope?label=download&color=brightgreen)](https://github.com/gzimbric/TickScope/releases/latest)
[![build](https://github.com/gzimbric/TickScope/actions/workflows/build.yml/badge.svg)](https://github.com/gzimbric/TickScope/actions/workflows/build.yml)
[![licence GPL-3.0](https://img.shields.io/badge/licence-GPL--3.0-blue.svg)](LICENSE)
[![Paper 1.18.2+](https://img.shields.io/badge/Paper-1.18.2%2B-orange.svg)](https://papermc.io)
[![Folia](https://img.shields.io/badge/Folia-supported-8a5cf5.svg)](https://papermc.io/software/folia)
[![Java 17+](https://img.shields.io/badge/Java-17%2B-red.svg)](https://adoptium.net)

**Upgrading from 1.x:** 2.0 changes several metric names and expresses tick duration and ping
in seconds. Update dashboards and alerts with the [migration guide](docs/metric-migration.md).

TickScope is a lightweight Prometheus exporter for Minecraft Paper and Folia servers. The
dependency-free plugin exposes tick health, players, per-world counters, JVM and CPU statistics,
and player event counters for dashboards in Grafana.

```text
mc_tick_duration_seconds{server="paper",statistic="p99"} 0.0216
mc_tps{server="paper",window="1m"} 20
mc_players_online{server="paper"} 4
mc_world_entities_by_type{server="paper",world="world",type="chicken"} 35
```

## Highlights

- Exact p50, p95, and p99 tick times from Paper's raw tick-duration window, plus a cumulative
  tick-time histogram for `histogram_quantile` across any window and across servers
- Player-active regional TPS and average MSPT summaries where the Folia-compatible server API
  exposes them (including Canvas)
- Per-world entities, entity types, tile entities, chunks, players, and chunk load, unload and
  generation counters
- JVM memory areas and pools, NIO buffer pools, threads, garbage collection, process CPU,
  open file descriptors, and uptime
- Server and per-world view and simulation distance, online mode, and whitelist state
- No runtime dependencies, outbound telemetry, database, or embedded framework
- Main-thread-safe snapshots; HTTP scrapes never call Bukkit or block a tick
- Optional bearer authentication and failure-safe configuration reloads
- One jar for Paper and Purpur 1.18.2+, plus Folia and Canvas on supported modern releases

## Quick start

1. [Download the latest release](https://github.com/gzimbric/TickScope/releases/latest).
2. Put `TickScope-*.jar` in the server's `plugins/` directory and restart.
3. Scrape the default endpoint at `http://127.0.0.1:9101/metrics`.

```yaml
scrape_configs:
  - job_name: minecraft
    static_configs:
      - targets: ["127.0.0.1:9101"]
```

The default endpoint is open but bound to loopback. When Minecraft runs in Docker, follow the
[Docker installation notes](https://github.com/gzimbric/TickScope/wiki/Installation#running-in-docker)
before changing the bind address. Configure bearer authentication and TLS whenever metrics cross
a network you do not fully control.

## Grafana dashboard

<img src="assets/grafana/dashboard-preview.png" width="900" alt="TickScope Grafana dashboard showing players, TPS, exact MSPT percentiles, and heap use">

[Download the dashboard JSON](assets/grafana/tickscope-dashboard.json), import it into Grafana,
and select the Prometheus data source that scrapes TickScope. A built-in server selector supports
one Paper server or a network of independently labeled backends.

## Collection health and alerting

Track collection freshness and failures even when the HTTP endpoint remains reachable.
Folia sampling publishes partial coverage and bounds outstanding work per player. World
exclusions and an entity-type allowlist help control collection scope.

See [health metrics, filters, and setup instructions](docs/monitoring.md), the
[Prometheus alert rules](assets/prometheus/tickscope-alerts.yml), and the optional
[per-server dashboard](assets/grafana/tickscope-per-server-dashboard.json).

## Documentation

The full manual lives in the [TickScope wiki](https://github.com/gzimbric/TickScope/wiki).
See the [2.0 metric migration guide](docs/metric-migration.md) for changed names and units.

| Guide | Covers |
|---|---|
| [Installation](https://github.com/gzimbric/TickScope/wiki/Installation) | Requirements, upgrades, Prometheus, and Docker |
| [Configuration](https://github.com/gzimbric/TickScope/wiki/Configuration) | Every setting, bearer authentication, and commands |
| [Metrics reference](https://github.com/gzimbric/TickScope/wiki/Metrics) | Metric names, labels, semantics, and PromQL notes |
| [Grafana and Prometheus](https://github.com/gzimbric/TickScope/wiki/Grafana-and-Prometheus) | Scrape, remote-write, and dashboard examples |
| [Design and privacy](https://github.com/gzimbric/TickScope/wiki/Design-and-Privacy) | Architecture, collection cost, and security model |
| [Troubleshooting](https://github.com/gzimbric/TickScope/wiki/Troubleshooting) | Compatibility, missing series, and lag diagnosis |
| [Development and releases](https://github.com/gzimbric/TickScope/wiki/Development-and-Releases) | Building, testing, releases, and support |
| [Metric stability](https://github.com/gzimbric/TickScope/wiki/Metric-Stability) | Compatibility guarantees for names, labels, and semantics |

## Compatibility

Paper 1.18.2+, Paper-compatible Purpur servers, Folia, and Folia-compatible Canvas servers are
supported. Spigot, Bukkit, Velocity, and BungeeCord are not supported. Install TickScope on each
backend in a proxy network and assign each server a unique `server-id`.

Minecraft 26.3 and 26.4 are listed for compatibility. CI compiles and tests against Paper's
26.3 and 26.4 APIs, and the plugin has been run on Paper 26.3, Folia 26.3 and Paper's 26.4
builds. Paper 26.4 is still in alpha, so use a stable Paper release for production servers.

Paper exposes a single server tick, so TickScope publishes exact `mc_tick_duration_seconds`,
`mc_tick_samples`, and `mc_tps` series there. Folia has no truthful server-wide equivalent. On Folia, those series are
intentionally absent and are replaced by `mc_folia_region_tps` summaries sampled at online player
locations. Servers exposing regional average tick times, including Canvas, also receive
`mc_folia_region_tick_duration_seconds`; this is average tick duration per player-active region
rather than a global percentile. Per-world entity totals, tile-entity totals, and the entity-type breakdown are
unavailable on Folia, because walking a world crosses region ownership boundaries; per-world chunk
and player counts, and all other server, player, event, JVM, and process metrics, remain
available.

On Paper those three series come from a slower scan (`entity-types.interval-ticks`, 600 ticks by
default). It inspects at most `entity-types.chunks-per-tick` loaded chunks on each tick, 32 by
default. A scan may therefore span multiple ticks; its totals are an approximate view of the
world over that interval.

## Download and support

- [Download on GitHub](https://github.com/gzimbric/TickScope/releases/latest)
- [Download on Modrinth](https://modrinth.com/plugin/tickscope)
- [Download on Hangar](https://hangar.papermc.io/gzimbric/TickScope)
- [Report a bug](https://github.com/gzimbric/TickScope/issues/new?template=bug_report.yml)
- [Request a feature](https://github.com/gzimbric/TickScope/issues/new?template=feature_request.yml)
- [Ask a question](https://github.com/gzimbric/TickScope/discussions)
- [Report a security issue privately](https://github.com/gzimbric/TickScope/security/advisories/new)

TickScope is maintained by [Gabe Zimbric](https://github.com/gzimbric) and licensed under
[GPL-3.0-or-later](LICENSE).
