---
name: kronos-dev-docs
description: >
  Kronos-ORM documentation maintainer guide for kronos-docs and related user-facing
  docs. Use this skill when editing, reviewing, reorganizing, auditing, or verifying
  Kronos documentation, including kronos-docs Angular/ng-doc pages, docs routes,
  bilingual en/zh-CN content, README installation examples, blog/homepage copy,
  documentation task lists, code snippets, links, build checks, and syncing
  documentation changes back into .agents/skills/kronos-orm-guide.
---

# Kronos Dev Docs

Use this skill to keep Kronos user documentation accurate, bilingual, navigable, and aligned with the current repository implementation.

## Local Troubleshooting Notes

If this skill directory contains a developer-local `Evolution.index.md`, consult matching entries when diagnosing recurring failures. Keep confirmed, reusable findings in local `evolution/` files; both paths are Git-ignored and optional. Initialize personal notes from the [empty index template](../kronos-dev-guide/assets/troubleshooting-index.template.md) and [record example](../kronos-dev-guide/assets/troubleshooting-record.example.md).

## Source Of Truth

Read these before significant docs work:

1. Neighboring `kronos-docs` pages in the same language and module
2. Current source/tests/README files for any API, dependency, version, or behavior claim

## Repository Map

- `kronos-docs/`: Angular 22 + NgDoc 22 user documentation app. Use Node.js from `kronos-docs/.node-version` and the pnpm version declared in `package.json`.
- `kronos-docs/src/app/docs/`: docs source pages.
- `kronos-docs/src/app/docs/en/`: English documentation tree.
- `kronos-docs/src/app/docs/zh-CN/`: Chinese documentation tree.
- Current docs section directories are numbered by IA order:
  `1.getting-started`, `2.mapping`, `3.query`, `4.mutation`, `5.database`,
  `6.configuration`, `7.advanced`, and `8.resources`.
- `kronos-docs/src/app/docs/macros/`: Nunjucks macros used by pages.
- `kronos-docs/src/assets/blogs/en/` and `kronos-docs/src/assets/blogs/zh-CN/`: blog markdown.
- `kronos-docs/src/assets/i18n/`: homepage/navigation translations.
- `kronos-docs/src/app/routes/home/`: homepage copy and install code snippets.
- `kronos-docs/src/app/routes/blog/`: blog listing metadata.
- `README.MD` and `README-zh_CN.MD`: top-level user-facing install and overview docs.
- `.agents/skills/kronos-orm-guide/`: user-facing Codex skill that must stay aligned with docs.

Do not treat these as source-maintained docs:

- `kronos-docs/docs/`
- `kronos-docs/ng-doc/`
- `kronos-docs/node_modules/`

They are generated output or dependencies unless the user explicitly asks otherwise.

## Current Documentation Locks

Use the current repository implementation as the source of truth.

- Keep all usage documentation aligned with the latest implementation and supported API. Write direct setup, usage and behavior instructions. Record version changes, upgrade history and migration notes only on the bilingual release-notes pages.
- Keep development progress, verification matrices, pending acceptance and implementation status in local task records. Ordinary usage pages describe the supported behavior directly.
- Keep both KMP guides and the downloadable example aligned with the 12 Native targets. Preserve `iosX64` for the iOS simulator. Kotlin/Native 2.5.0 requires Apple Silicon on macOS. JVM applications still run on Intel Macs.
- Use the current target release `0.5.0` in recommended user-facing dependency snippets and Kotlin `2.5.0` in build setup. Snapshot coordinates belong in source-development setup when needed.
- In `kronos-docs/src/app/docs` Markdown, source current Kronos versions from the docs macros instead of hard-coding them. Use `{{ $.kronosVersion() }}`, `{{ $.kronosSnapshotVersion() }}`, and `{{ $.kronosSnapshotBadgeVersion() }}` after the page imports its language macro file.
- README files, homepage TypeScript snippets, module READMEs, and blog assets do not share the `kronos-docs` Markdown macro pipeline; keep their version text explicit or use local constants when the file already has that pattern.
- Verify the current repository development version with `scripts/run version show` before changing source-development or snapshot-specific text.
- Current Kotlin catalog is in `libs.versions.toml`; verify before updating Kotlin requirements.
- Complete database dialects are MySQL, PostgreSQL, SQLite, H2, SQL Server, Oracle, and DM8. H2 uses standard quoted identifiers, a dedicated MERGE renderer, INFORMATION_SCHEMA metadata, and JDBC generated keys for identity inserts. DM8 uses Oracle-compatible query and metadata SQL with DM8-native identity-column DDL.
- `Kronos` global configuration is direct property assignment on the `Kronos` object; do not document `Kronos.init { ... }` unless it exists again.
- `KronosJdbcWrapper` lives in `com.kotlinorm.wrappers`, takes a `DataSource`, optional `DBType`, and `KronosJdbcConfig` block; database type is inferred from JDBC metadata when `databaseType` is not supplied.
- Public user docs should explain available APIs, configuration, observable behavior, and troubleshooting. Keep compiler FIR/IR internals, maintainer test infrastructure, service-discovery details, and implementation pipeline details out of ordinary docs navigation.
- Android/JVM SQLite has a dedicated `database/android-sqlite` chapter. Keep Android setup, wrapper behavior, transactions, logging, and example links there; installation, data-source wrapper, custom-wrapper, transaction, and logging pages retain short Android headings that link to this chapter.

Version upgrade docs checklist:

- For `kronos-docs/src/app/docs`, update `kronos-docs/src/app/docs/macros/common.njk` instead of hard-coding dependency versions in pages.
- For README files, homepage snippets, module READMEs, and blog assets, update literal Kronos coordinates manually because they do not run through docs macros.
- Update release notes in both languages and the `@status:primary` value on each release-notes `ng-doc.page.ts`.
- Sync `.agents/skills/kronos-orm-guide/` after changing any user-facing dependency version or install example.
- Preserve historical release-note sections and compatibility-table rows for old versions.
- Compatibility-table rows use explicit release versions. Updating the current dependency-version macro must not relabel an older IDEA/KEFS combination.

## NgDoc Structure Rules

Each docs page normally has:

```text
kronos-docs/src/app/docs/<lang>/<section>/<page>/
|-- index.md
`-- ng-doc.page.ts
```

Each section has `ng-doc.category.ts`.

When adding, moving, or renaming pages:

- Keep `en` and `zh-CN` structures mirrored unless there is a deliberate documented exception.
- Keep route semantics identical across languages. The category route carries the language prefix, such as `en/database` or `zh-CN/database`; page routes should match.
- Current category routes:
  - `en/getting-started` / `zh-CN/getting-started`
  - `en/mapping` / `zh-CN/mapping`
  - `en/query` / `zh-CN/query`
  - `en/mutation` / `zh-CN/mutation`
  - `en/database` / `zh-CN/database`
  - `en/configuration` / `zh-CN/configuration`
  - `en/advanced` / `zh-CN/advanced`
  - `en/resources` / `zh-CN/resources`
- Page link routes use the category route segment plus the page route, for example `query/select`, `mutation/insert`, `mutation/last-insert-id`, `database/dialect-support`, `configuration/global-config`, and `advanced/cascade-select`.
- Check `route` and `order` for duplicates inside each category.
- Keep `title` localized but technically equivalent.
- The Angular and static readers apply the article banner through `src/docs-reader.css`. Keep decorative artwork out of page Markdown and register only the interactive examples the page uses.
- Update `$.keyword(...)` links after route changes.
- Check category order. Existing English category order values are large (`1001`, `1002`, etc.) while Chinese category orders are smaller; preserve existing navigation intent unless the task is information architecture work.

## Markdown And Macro Style

Before editing a page, read at least two neighboring pages in the same language and module. Match their title levels, paragraph density, code block metadata, callout style, and link syntax.

Common page header:

```njk
{% import "../../../macros/macros-en.njk" as $ %}
```

For Chinese pages, import:

```njk
{% import "../../../macros/macros-zh-CN.njk" as $ %}
```

Use existing macros:

- `{{ $.title("select") }}`
- `{{ $.annotation("Table") }}`
- `{{ $.code("KPojo") }}`
- `{{ $.kronosVersion() }}`
- `{{ $.kronosSnapshotVersion() }}`
- `{{ $.kronosSnapshotBadgeVersion() }}`
- `{{ $.params([...]) }}`
- `{{ $.members([...]) }}`
- `{{ $.keyword("query/select", ["Select"]) }}`

Keep `$.keyword(...)` calls on one logical line unless the existing formatter has already proven the split safe. Bad route strings can produce broken links.

Use existing callout style:

```markdown
> **Note**
> Short, specific note tied to the current API.

> **Warning**
> Short, specific warning about configuration or behavior.
```

Use code fence metadata consistently, for example ` ```kotlin group="Case 1" name="kotlin" icon="kotlin" {1}`.

Use `group="..."` only for code fences that should render as tabs for one example unit. A group is appropriate when the fenced blocks are alternative views of the same example, such as Kotlin plus MySQL/PostgreSQL/SQLite/SQLServer/Oracle SQL, or Kotlin plus the direct result/params for the same call. Do not reuse a page-level topic name as the group across unrelated sections. When a page has multiple independent examples under different headings, give each example its own group, for example `Table column model`, `Default value`, and `Timestamp fields` instead of one shared `TableColumn`.

Before finalizing pages with multiple fenced blocks, scan repeated `group` values. A repeated group that spans multiple `##` / `###` headings is usually a tab-merging bug unless the headings are deliberately part of one continuous example. Good groups typically have names like `kotlin`, `Mysql`, `PostgreSQL`, `SQLite`, `H2`, `SQLServer`, `Oracle`, `DM8`, `result`, or `params` for the same scenario; risky groups have many unrelated names such as `model`, `default`, `timestamps`, `insert params`, and `update params` under one broad topic.

For SQL examples, preserve the existing dialect order when showing multiple outputs: MySQL, PostgreSQL, SQLite, H2, SQLServer, Oracle, DM8.

## Writing Rules

- Keep docs API-first and example-driven.
- Explain what the user can do, how to configure it, and what SQL/result/behavior to expect.
- Write every substantive description as an example-backed unit: one user action, API, configuration item, or observable behavior per short section.
- Pair important claims with a nearby Kotlin snippet, configuration block, generated SQL, result example, command output, or a direct link to the page that contains that example.
- Use lists and tables as navigation, checklists, or compact indexes. Add the runnable or inspectable examples in the same section or immediately after the list.
- Keep English concise and natural for the existing English docs.
- Keep Chinese direct, compact, and consistent with current terminology.
- Keep facts aligned between English and Chinese, but do not force word-for-word translation.
- Prefer current recommended API only in ordinary docs.
- Put migration history, old syntax comparisons, or compatibility notes only in changelog or migration-style pages.
- Do not write "new in this module", "compared with the previous version", or similar release narration in ordinary docs body.
- Do not invent modules, integrations, annotations, config properties, or dialect support.
- Use examples from current tests, source, README, or verified snippets.

## High-Risk Checks

Use these scans after broad docs edits, adapting scope to the changed files:

```bash
rg -n "0\\.1\\.0|latest\\.release|kronos-jdbc-wrappere|com\\.kotlinorm\\.kronos-jdbc-wrapper|Kronos\\.init|lineHumpStrategy|dateFormat\\b|@updateTime|enabled = false" kronos-docs README.MD README-zh_CN.MD
rg -n "\\{\\{ [0-9]+kronos|0\\.2\\.1|0\\.2\\.2-SNAPSHOT|0\\.2\\.2--SNAPSHOT" kronos-docs/src/app/docs -g "*.md"
rg -n "class-definition|3\\.database|4\\.advanced|5\\.plugin|6\\.concept|7\\.ai|database/(insert-records|delete-records|update-records|upsert-records|select-records|select-join-tables|subqueries)|advanced/cascade-query|plugins/last-insert-id|\\$\\.keyword\\(\"$" kronos-docs/src/app/docs
rg -n "route:|order:|title:|@status" kronos-docs/src/app/docs/en kronos-docs/src/app/docs/zh-CN
```

These scans are not automatic proof of failure. Inspect matches and decide whether each is stale docs content, generated/dependency content, or acceptable historical text.

Known high-risk patterns:

- Stale Kronos or Kotlin versions in runnable install snippets; the current target release is `0.5.0` with Kotlin `2.5.0`.
- Hard-coded current Kronos versions in `kronos-docs/src/app/docs` Markdown when the value should come from `$.kronosVersion()` or the snapshot macros.
- Broken version macro text such as `{{ 9kronosVersion() }}` after shell or Perl replacements.
- `latest.release` in copyable dependency examples.
- Wrong artifact coordinate separators, especially `com.kotlinorm.kronos-jdbc-wrapper` instead of `com.kotlinorm:kronos-jdbc-wrapper`.
- Misspelled `kronos-jdbc-wrappere`.
- Nonexistent `Kronos.init { ... }`.
- Old global config symbols such as `lineHumpStrategy` and `dateFormat`.
- Lowercase `@updateTime`.
- Annotation examples using nonexistent `enabled = false` if the current annotation does not support it.
- Links to stale routes from the old IA, including `class-definition/*`, `3.database/*`, `4.advanced/*`, `5.plugin/*`, `6.concept/*`, `7.ai/*`, `database/select-records`, `advanced/cascade-query`, and `plugins/last-insert-id`.
- Cross-language macro imports.
- Empty placeholder pages left in navigation.

## Verification

Prefer narrow verification first, then broad checks when the change is user-facing or structural.

For docs app build:

```bash
cd kronos-docs
pnpm build
```

For local preview:

```bash
cd kronos-docs
pnpm start
```

For unified docs deployment build:

```bash
cd kronos-docs
./deploy-docs.sh
```

When touching snippets that claim to compile, verify against source/tests where possible. Report any remaining verification gaps in the final handoff.

## Mandatory ORM Guide Sync

After changing user-facing Kronos docs, refresh:

```text
.agents/skills/kronos-orm-guide/
```

At minimum, check and update:

- `.agents/skills/kronos-orm-guide/SKILL.md`
- `.agents/skills/kronos-orm-guide/references/advanced.md`
- `.agents/skills/kronos-orm-guide/references/annotations.md`

The ORM guide must match the docs for:

- installation coordinates and versions,
- Kotlin/JDK requirements,
- `Kronos` global configuration,
- `KPojo` and annotation examples,
- CRUD/query/update/delete/upsert syntax,
- condition DSL, join, subquery, projection, and function examples,
- transactions, table operations, cascade, logic delete, optimistic lock,
- database dialect support and wrapper usage.

If the docs change invalidates guide examples, update the guide in the same task.

## Workflow

1. Read neighboring docs pages and the relevant source material.
2. Inspect current source/tests for every API or version claim.
3. Check the worktree before editing; do not overwrite unrelated user changes.
4. Edit English and Chinese counterparts together when the technical fact changes.
5. Update routes/categories/links/i18n/blog metadata when moving or adding pages.
6. Refresh `.agents/skills/kronos-orm-guide/` after user-facing docs edits.
7. Run targeted scans and, when feasible, `pnpm build`.
8. Report which docs, guide files, verification commands, and remaining gaps changed.

## When In Doubt

- Prefer current source and tests over old docs.
- Prefer preserving established docs style over introducing a new prose pattern.
- Prefer a short verified example over a broad unverified feature claim.
- Prefer linking to one authority page over duplicating long explanations across pages.

## Website Runtime And Static Output

- `src/app/locale/locale.service.ts` owns language state. Documentation URL language takes precedence; before Angular initial navigation, the service reads a valid documentation hash deep link. Persisted preferences and browser language apply to language-neutral pages. Keep Transloco, `html.lang`, and navigation aligned through this service. `AppService` remains a facade for homepage/blog components.
- Language switches preserve the current document path, query parameters, and heading fragment. Do not add component-local `setActiveLang` calls or page reloads.
- `DocumentationComponent` owns layout. Theme lifetime, NgDoc source/heading-link compatibility, and Markdown copying belong to their dedicated directive/component files in the same directory. Scope DOM compatibility observers to the documentation host and clean up on destruction.
- `scripts/docs-model.mjs` reads route/title/order metadata. `check-docs.mjs` checks bilingual routes, page/category orders, macro language, keywords and local documentation links.
- `pnpm build` compiles NgDoc and Angular, then builds readable static pages from the generated NgDoc `headerContent` and `pageContent`. It also generates search indexes, canonical/alternate links, sitemap, robots and static-route redirects. `check-static-docs.mjs` validates every output route/anchor, code alternative, table and metadata field. Generated HTML is not source-maintained.
- Static documentation lives at `/documentation/<language>/<section>/<page>/`; the Angular interactive application retains `/#/documentation/...`. Keep both reachable. This pipeline emits static documentation HTML; Angular SSR/hydration requires its own server-safe application setup.
- A one-label `$.keyword("route", ["Page"])` targets the page without guessing an anchor from display text. Two-label links target an actual section heading; keep their section label synchronized with the generated heading ID. Confirm with the static link gate.
- `deploy-docs.sh` uses `scripts/merge-site.mjs` to combine Angular/static and Dokka outputs. Preserve `/api/*` before exact static documentation rules and the final SPA fallback.

Run these checks for website architecture or navigation changes:

```bash
cd kronos-docs
pnpm test:policies
pnpm check:links
pnpm build
pnpm run test --watch=false --browsers=ChromeHeadless
```

On macOS, set `CHROME_BIN` to the installed Chrome executable if Karma cannot find it. Run the full Angular test command after NgDoc generation; `test:architecture` is available for isolated behavior checks while generated pages are being rebuilt.
