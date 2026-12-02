# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

IoT Watch — CRA's customization of OpenRemote, based on the [openremote/custom-project](https://github.com/openremote/custom-project) template. It runs next to the CRA IoT Platform and visualizes device data for CRA customers: the platform's HTTP egress posts device messages to a custom, API-key-authenticated HTTP ingest endpoint, which writes each message to the asset's `rawValue`; a decode service then turns `rawValue` into typed attributes. Data is modelled as custom asset types, and customers (one Keycloak realm each, local Keycloak users, optionally CRA SSO login for users pre-created in the realm) view it in Manager UI dashboards and on the Fleet page of the IoT Watch manager app. The MQTT egress → built-in OpenRemote MQTT agent path is still supported but no longer used — both paths write the same `rawValue`, so decode serves both.

TEST/PROD run the **unmodified official OpenRemote images** on CRA Kubernetes (Helm charts in a separate repository). This repo is never built into a custom OpenRemote image — it produces extension JARs (custom asset types, services), the manager app and the Keycloak login theme, which CI packs into one content image (`iot-watch/deployment`). On Kubernetes an init container copies the image content into an emptyDir, and the manager pod mounts only `/deployment/manager/extensions` and the app folder from it; the manager loads every JAR in that extensions folder. The Keycloak pod does the same with `/content/keycloak/themes`, mounted at `/deployment/keycloak/themes` (the OpenRemote Keycloak image's theme folder). The setup and agent JARs are not deployed. The `manager_config.json` ConfigMap (a chart value) owns the git-managed keys `pages`, `languages` and `loadLocales`, the Manager UI's Appearance page owns `realms`, and the map settings stay with the environment's deployment configuration, not this repo's image. Groovy rules are authored in the Manager UI and only backed up here.

## License constraint — everything here becomes public

OpenRemote is AGPL-3.0, so all modifications are published on the public GitHub mirror https://github.com/cra-cz/iot-watch. Never commit secrets, tokens, customer data, or internal-only information; assume every commit on `main` will be public.

## Git workflow

- `origin` = CRA GitLab (`git@INTERNAL-GITLAB-HOST:iot-platform/other/iot-watch.git`), where daily work is pushed.
- `upstream` = the OpenRemote custom-project template on GitHub, fetch-only (push URL is `DISABLED` on purpose). Sync by `git fetch upstream && git merge upstream/main` — always merge, never rebase (see README, "Upstream repository synchronization").
- Keep README changes conflict-friendly: the template's section order is preserved deliberately so upstream merges stay small.

## Build and run commands

Java (Gradle multi-project; `settings.gradle` auto-includes every directory containing a `build.gradle`):

```bash
./gradlew clean installDist        # build all modules; extension JARs land in deployment/build/image/manager/extensions/ (CI packs the model and manager JARs into the deployment content image)
./gradlew test                     # run tests (test/ module)
./gradlew :ui:component:model:generateTypeScript   # regenerate ui/component/model/src/model.ts after changing model/ classes
```

UI (Yarn 4 workspaces `ui/app/*`, `ui/component/*`; run `yarn install` at repo root first):

```bash
docker compose -f profile/dev-ui.yml -p iot-watch up -d   # backend for UI dev (pulls pinned deploy.yml from GitHub)
cd ui/app/fleet && yarn run serveNoModelBuild --env managerUrl=http://localhost:8080 --env keycloakUrl=http://localhost:8081/auth
                                                          # dev server, http://localhost:9000/fleet/?realm=<realm>
yarn run build                                            # production build (in the app directory)
yarn workspace @openremote/fleet test                     # fleet app unit tests (vitest)
```

Plain `yarn run serve` also rebuilds the model and currently fails on existing tsc errors. Restart the dev server after any Gradle build, which regenerates `model.ts`.

Full local stack: `./gradlew clean installDist`, then `docker build -t openremote/deployment:develop ./deployment/build/` and `OR_HOSTNAME=localhost OR_ADMIN_PASSWORD=secret DEPLOYMENT_VERSION=develop docker compose -p iot-watch up -d` (requires `openremote/profile/deploy.yml`, see README).

## Architecture and where changes go

Java modules mirror OpenRemote's package layout (`org.openremote.*`) and plug into the manager via `META-INF/services` registrations — a new provider/service class does nothing until it is listed in the corresponding `META-INF/services` file:

- `model/` — **custom asset types, the main customization.** Asset classes + `AssetModelProvider` registration, including `ElectricityIntervalMeterAsset` (interval data, 15 min unless `interval_minutes` says otherwise: `power_total`, `energy_active_interval`, `energy_consumption_day`, `interval_count_day`; deliberately no meter state or total). Also holds the JAX-RS contracts in `org.openremote.model.iotwatch`: the HTTP ingest (`IngestResource` + envelope DTOs) and the fleet search and export (`FleetResource`, `FleetQuery`, `FleetQueryResult`, `FleetRow`, `FleetColumns` with the export register groups in `EXPORT_REGISTERS`, the interval export in `EXPORT_INTERVALS` and the per-type silent threshold (`DEFAULT_SILENT_AFTER` 24 h, `SILENT_AFTER` 48 h for the interval meter, `silentAfter(type)`, sent to the UI as `FleetRow.silentAfterMs`), `FleetExportRequest`, `FleetExportOptions`, `FleetExportReport`). After any change here, regenerate the TypeScript model so the UI sees the new types.
- `agent/` — custom protocol agents (template example only, not used). Data ingestion does not go through a custom agent: the active path is the HTTP ingest endpoint (see `manager/`). The built-in OpenRemote MQTT agent (configured in the Manager, no custom code) remains supported but is no longer used.
- `manager/` — custom manager services (`ContainerService` registration). Holds the IoT Watch runtime services in `org.openremote.manager.iotwatch`: `IotWatchIngestService` (the API-key-authenticated HTTP ingest endpoint, enabled by manager configuration; writes device messages to `rawValue`) and `IotWatchDecodeService` (reacts to committed `rawValue` events and writes typed attributes via a `DecoderRegistry`/`DecodePlan`; replaced the former Groovy decode rules; `rawValue` of an `ElectricityIntervalMeterAsset` is routed via the marker `IntervalMeterDecoder` to `IntervalMeterProcessor`, which parses the `readings` list (`IntervalReadings`), batch-upserts the interval data points through `DatapointIntervalStore` so a re-sent interval replaces the stored value, recomputes each touched Prague day from the database (`IntervalDays`: an interval belongs to the day containing `measured_at − 1 ms`, daily points stamped 23:59:59.999) and sends at most 4 attribute events; after each CREATE/UPDATE of an interval meter `AttributeTimestampReset` resets the timestamp of its value-less measurement attributes to 0 so past data is not outdated — see the mandatory upgrade check under "Version pinning"), and `IotWatchFleetService` (`POST /api/{realm}/fleet/query` behind the Fleet page; reads only through `authorizeAssetQuery`, never filters on or returns `rawValue`, and drops matches on attributes a restricted user cannot read; primary registers overridable via `OR_IOTWATCH_FLEET_PRIMARY_REGISTER`; the interval meter's primary register is `energy_consumption_day`). The same service serves the CSV export behind the Fleet page's export dialog: `POST /api/{realm}/fleet/export/options` (exportable meter types among the matched devices with their register groups, and the allowed periods) and `POST /api/{realm}/fleet/export` (one CSV for one meter type: a Monthly or Daily report with one row per device and period over an inclusive range in `Europe/Prague`, up to 24 months or 366 days ending at the last finished period; per register group start, end and consumption values from `FleetColumns.EXPORT_REGISTERS`; the interval meter instead gets `consumption_kWh`, `intervals_received` and `intervals_expected` (minutes of the period ÷ the asset's `interval_minutes`, default 15: 92/96/100 per day) via `PeriodValueRepository.sumPerPeriod`, read via `FleetExporter` and the raw-SQL `PeriodValueRepository`); configured by `OR_IOTWATCH_EXPORT_MAX_ROWS` (rows per file, default 1,000,000), `OR_IOTWATCH_EXPORT_MAX_CONCURRENT` (default 2, more get 429) and `OR_IOTWATCH_EXPORT_PERMIT_TIMEOUT_MINUTES` (a held export slot is reclaimed after it, default 60). `IotWatchSsoService` configures CRA SSO login (Keycloak identity brokering) in every realm, master included, or only in `OR_IOTWATCH_SSO_REALMS`, at startup and on every realm creation, enabled by `OR_IOTWATCH_SSO_ISSUER`, `OR_IOTWATCH_SSO_CLIENT_ID` and `OR_IOTWATCH_SSO_CLIENT_SECRET` (optional `OR_IOTWATCH_SSO_ALIAS`, `OR_IOTWATCH_SSO_DISPLAY_NAME`, `OR_IOTWATCH_SSO_LOGOUT`): `SsoRealmConfigurer` creates the first-login flow "Detect existing broker user" + "Automatically set existing user" (SSO identities only link to pre-created realm users, never auto-create) and the OIDC provider from the issuer's discovery document (`OidcDiscovery`); it owns both (manual console edits are overwritten on the next start, except unknown config keys and a disabled provider, which stays disabled), refuses a hand-extended flow, reads the discovery document once per start (an unreachable issuer skips the startup reconcile and is retried on the next realm creation), and never removes a provider (rollback: the local runbook `docs/runbooks/enable-sso-realm.md`, not in the repository). `IotWatchManagerConfigService` runs after OpenRemote's `ConfigurationService` and applies the keys `pages`, `languages` and `loadLocales` from `{OR_CUSTOM_APP_DOCROOT}/manager_config.json` onto the persisted copy under `/storage/manager` that the Appearance page writes and that otherwise shadows the ConfigMap for good, saving only when the content differs (helper `ManagerConfigMerge`); `realms` stays owned by the Appearance page, and `manager` must not be set in the ConfigMap, because OpenRemote's typed serialisation (every read and save of the file) would materialise its primitive fields (`loadIcons`, `loadDescriptors`, `applyConfigToAdmin`) as `false` and break the UI; removing the chart value leaves the last applied values on the volume, `pages: {}` clears them.
- `setup/` — setup tasks (`SetupTasks` registration). Still the unmodified template: it creates realm `custom` and user `custom` (`CUSTOM_USER_PASSWORD`) and nothing IoT-Watch-specific. Customer realms, users and assets are created in the Manager UI; local demo data comes from `docs/runbooks/seed-demo-data.py` (local only).
- `ui/app/fleet` — the IoT Watch manager app: a copy of the OpenRemote manager app's entry point (`src/index.ts`, keep in step with upstream on upgrades) plus the Lit-based fleet search and overview page as a "Fleet" main menu item. It installs to `deployment/build/image/manager/app/manager`, where the manager serves it at `/manager` instead of the built-in app (custom app docroot first); `ui/app/custom-react` — React example from the template; `ui/component/model` — TypeScript model generated from `model/` (do not edit `src/model.ts` by hand); `ui/component/rest` — REST client.
- `deployment/` — deployment content for local docker compose, packed into the `deployment` image (on Kubernetes the extension JARs, the manager app and the Keycloak themes are delivered through the content image built in CI; the Manager UI configuration and map settings below are not): Manager UI configuration (`manager/app/manager_config.json`, logos), Keycloak themes, map settings. `keycloak/themes/cra` is the CRA login theme (only `login/template.ftl` overrides a Keycloak template; it renders the "CRA account" identity provider block, see `keycloak/themes/README.md`); the Manager UI configuration and map settings are still template content. If a realm in `manager_config.json` restricts its menu with `headers`, it must list `"fleet"`.
- `profile/` — dev Docker Compose profiles (`dev-ui.yml` for UI work, `dev-testing.yml` for Keycloak theme work).

Removed template examples are preserved as how-to guides in `docs/examples/` — check there before reinventing a mechanism. Currently: `custom-rest-endpoint.md` (custom JAX-RS endpoint: `*Resource.java` interface in `model/`, implementation registered via `ManagerWebService.addApiSingleton` in a `ContainerService`, typed TS client from `./gradlew :ui:component:rest:generateTypeScript`; with zero `*Resource.java` files in `model/` the build writes a dummy `ApiClient` — this is expected).

## Asset model changes

OpenRemote copies descriptor meta into an attribute when the asset is created and never re-merges it; required attributes are validated on every save; optional attributes are not added to existing assets automatically, and rules cannot create attributes. Every `model/` change that affects existing assets therefore needs a migration script (pattern: `docs/runbooks/migrate-*.sh`, local only — dry run by default, `--apply` to write). When adding an attribute, migrate first and then let the decoder or rule write it; when removing one, change the rule first and then migrate.

## CI and testing

GitLab CI (`.gitlab-ci.yml`): the `auto-release` component computes `NEXT_VERSION`; `build:gradle` runs `./gradlew test`, `installDist` (UI apps excluded) and the TypeScript model/REST client generation; `build:fleet-app` builds the manager app with Yarn from the Nexus npm proxy; `build:deployment:image` pushes the `iot-watch/deployment` content image (the model and manager JARs under `/content/extensions`, the manager app under `/content/apps/manager`, the Keycloak themes under `/content/keycloak/themes`; tag `$NEXT_VERSION` on `main`, `<sha>-<branch>-<pipeline>` elsewhere), referenced by the manager Helm value `or.custom.image` and by the Keycloak Helm chart. MR and tag pipelines run no jobs, and CI does not run the vitest UI tests. `.github/workflows/ci_cd.yml` is the upstream template workflow and is not used for CRA builds.

Container specs (`IngestEndpointTest`, `FleetEndpointTest`) run only with `OR_CONTAINER_TESTS=true` and wipe the local docker dev stack (realm `custom`, demo data) — never run them against a stack you care about. Use `docs/runbooks/check-fleet-search.py` (read-only) to check the fleet endpoint against seeded data.

## Version pinning

The OpenRemote version (currently 1.32.1) is pinned in three places that must stay in sync when upgrading: `gradle/libs.versions.toml` (`openremote = "..."`), `@openremote/*` dependency versions in `ui/app/*/package.json`, and the `x-base` URL anchors in `profile/dev-*.yml`. The project's own version comes from git tags via the axion-release plugin (`./gradlew currentVersion`).

The manager also checks the Keycloak version at startup: 1.32.x refuses to start against anything older than Keycloak 26.7.0, so the Keycloak image must be bumped alongside it (Helm charts for TEST/PROD, `openremote/keycloak:latest` locally).

### MANDATORY on every OpenRemote upgrade: interval meter timestamp reset

**`AttributeTimestampReset` depends on OpenRemote internals and must be re-verified on every new OpenRemote release before it is deployed. An upgrade must not be merged until this check passes.** Without it, a new `ElectricityIntervalMeterAsset` may silently show no current values (empty Fleet Reading, empty asset page) for one to two days, while history and exports still look correct.

Why: OpenRemote stamps every attribute of a created or saved asset with the current time, even without a value, and `AttributeEvent.isOutdated()` drops every older event from the current value. Interval data always arrives with past timestamps. `IotWatchDecodeService` therefore resets the timestamp of the four value-less measurement attributes to 0 after each CREATE/UPDATE of an interval meter. `AssetStorageService.merge` cannot lower a timestamp, so the reset is a native jsonb `UPDATE asset SET attributes[...]` that mirrors `AssetStorageService.updateAttributeValue` (verified on 1.32.1 sources and the 1.34.0 runtime).

How to verify (all three):
1. Run the container spec `IntervalMeterTimestampResetTest` on a throwaway stack (see "CI and testing"; CI does not run container specs). Its two "OpenRemote still ..." features check the core behaviour: if one fails, the core changed and the reset may be obsolete or need rework. The other features check the reset itself.
2. Re-read `AssetStorageService.merge` and `updateAttributeValue`, `AttributeEvent.isOutdated()` and `Attribute.hasExplicitTimestamp()` in the new `openremote-manager`/`openremote-model` sources jars for changes to the timestamp handling or the `asset.attributes` jsonb layout.
3. On a local stack, create a new interval meter in the Manager UI, save it once more, post data with past `measured_at`, and check that the Fleet Reading shows the last finished day.

Known limitation, not a bug to fix in IoT Watch: OpenRemote stores data point timestamps in JVM local time (`Europe/Amsterdam` in the official image), so on the autumn DST day the intervals of the repeated hour overwrite each other. That day exports e.g. 96 of 100 expected intervals and lacks their energy; the export shows it honestly as incomplete. Re-check it on an upgrade only if OpenRemote moves data points to a timezone-aware column.

## Communication

Always communicate in English. All content you create — code comments, commit
messages, documentation, identifiers — must be in English, even when existing
code or files contain Czech.
