# Backend configuration

All credentials are supplied at runtime. None are stored in tracked files (AGF-S1-01).
If a required value is missing, the application **fails at startup**. The error names the missing placeholder (for example `Could not resolve placeholder 'CLOUDFLARE_R2_SECRET_KEY'`) and never prints secret values.

## Required environment variables

| Variable | Property | Profiles | Secret? | Notes |
|---|---|---|---|---|
| `DB_PASSWORD` | `spring.datasource.password` | all | **Yes** | |
| `APP_JWT_SECRET` | `app.jwt.secret` | all | **Yes** | At least 32 characters (HS256). Changing it logs out every user. |
| `CLOUDFLARE_R2_ACCESS_KEY` | `cloudflare.accessKey` | all | **Yes** | R2 API token access key ID |
| `CLOUDFLARE_R2_SECRET_KEY` | `cloudflare.secretKey` | all | **Yes** | R2 API token secret |
| `CLOUDFLARE_R2_ENDPOINT` | `cloudflare.endpoint` | all | No (contains the account ID) | `https://<account-id>.r2.cloudflarestorage.com` |
| `CLOUDFLARE_R2_BUCKET` | `cloudflare.bucket` | all | No | Use a different bucket per environment |
| `CLOUDFLARE_R2_PUBLIC_BASE_URL` | `cloudflare.publicBaseUrl` | all | No | Public host that serves bucket objects |
| `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USERNAME` | `spring.datasource.url` / `username` | `prod` | `DB_USERNAME`: treat as sensitive | The default profile uses `localhost:5432/agafari_menu` with user `postgres` |
| `DB_OWNER_USERNAME`, `DB_OWNER_PASSWORD` | `app.database.owner-*` | `prod`, only for a release that changes the database | **Yes** | See "Database users" |

## Optional environment variables

| Variable | Default | Profiles |
|---|---|---|
| `PORT` | `8080` | `prod` |
| `APP_JWT_EXPIRESMINUTES` | `120` | `prod` |
| `APP_BASE_DOMAIN` | `agafarimenu.com` | all |
| `APP_MENU_PALETTES_ENABLED` | `false` | all. Guest menu palettes (AGF-S2-41). While off, every menu shows Agafari Classic, publishing is refused and saved choices are kept. Turning it on in a shared environment needs Product Owner approval |
| `SPRING_PROFILES_ACTIVE` | none | Set to `prod` in production |

## Database users (AGF-S2-70)

In `prod`, the application works with two PostgreSQL users.

| User | Setting | Rights |
|---|---|---|
| Owner: the user the host creates with the database | `DB_OWNER_USERNAME`, `DB_OWNER_PASSWORD` | Builds and owns the tables. Set it only for a release that changes the database, then remove it and deploy again |
| Application | `DB_USERNAME`, `DB_PASSWORD` | Choose the name and password yourself. Reads and writes rows as listed in `DatabaseRights`; it can't change, empty or drop tables |

- **With the owner set**, the start creates the application's user if it's missing, migrates, and sets that user's password and exact rights.
- **Without it**, the start only checks. It stops, changing nothing, if a migration is waiting or if the application's user has too many or too few rights.
- **New table:** add it to `DatabaseRights`. `DatabaseRightsTest` fails until you do.
- **Locked rows:** `select ... for update` and `for share` need an update right on one column. For tables that never change, `DatabaseRights` names that column; the trigger still refuses the change.
- `app.database.separate-users` is on only in `prod`. Never turn it off there. Development, tests and the demo use one user as before.

## Transactional email (AGF-S2-32)

Password-reset emails go through Resend's web API. With no provider set, nothing is sent and the application works as before. **The `prod` profile refuses to start unless every required value below is valid.** It checks before it opens the database, lists all problems by variable name and never prints a value. It can't tell whether the key works: only a real send can.

| Variable | Secret? | In `prod` | Notes |
|---|---|---|---|
| `APP_EMAIL_PROVIDER` | No | Required: `resend` | Empty elsewhere = off. Refused in the demo |
| `APP_EMAIL_API_KEY` | **Yes** | Required | A Resend key with sending access only, limited to the sender domain. Environment only |
| `APP_EMAIL_FROM` | No | Required | One address, such as `Agafari <no-reply@your-domain>`, on a domain Agafari controls |
| `APP_EMAIL_REPLY_TO` | No | Optional | One address |
| `APP_PASSWORD_RESET_SECRET` | **Yes** | Required | At least 32 characters, different from `APP_JWT_SECRET`. Changing it cancels open reset links |
| `APP_PASSWORD_RESET_LINK_BASE_URL` | No | Required | `https://<website>/auth/reset-password` |

Verification emails are separate and **off** while `APP_EMAIL_VERIFICATION_SECRET` and `APP_EMAIL_VERIFICATION_LINK_BASE_URL` are empty. Setting both also makes checkout and plan requests require a verified email, so it needs a Product Owner decision. Production refuses to start with only one of them.

## First Super Admin (AGF-S2-66)

Created once, at startup, and only while no Super Admin exists. An existing account is never promoted, and no password is ever reset.

| Variable | In `prod` | Elsewhere |
|---|---|---|
| `APP_ADMIN_BOOTSTRAP_EMAIL` | Optional. Alone, it creates the account with a random password nobody knows; the admin then sets their own with "Forgot password" on the website. An invalid address, or one that already has an account, stops the start. Remove it afterwards | Needs the password too, and a profile that authorizes it (`app.admin.bootstrap.environment-authorized`) |
| `APP_ADMIN_BOOTSTRAP_PASSWORD` | **Never.** Stops the start | **Secret.** Environment only |

Whoever can read that mailbox can become Super Admin, so it needs its own two-step sign-in. Admins sign in at `/super-admin/login`. A Super Admin's password reset is recorded in the audit log.

## Local development

Pick one of these:

- **Option A — local file.** Copy `application-local.example.yml` to `application-local.yml` in the project root and fill in development values. The file is git-ignored and Docker-ignored. `application.yml` loads it automatically when it exists (`spring.config.import: optional:file:./application-local.yml`). Run the app from the project root so the relative path resolves.
- **Option B — environment variables.** Export the variables listed above in your shell or IDE run configuration.

Environment variables override values from the local file.

## Database schema and migrations (Decision A)

The schema comes from **Flyway** migrations in `src/main/resources/db/migration`; Hibernate only validates it (`ddl-auto: validate`).

| Profile | Flyway | Schema |
|---|---|---|
| default (development, PostgreSQL) | on, `baseline-on-migrate: true`, baseline version 1 | Fresh database: runs `V1__baseline.sql`. Existing development database built earlier by `ddl-auto`: recorded at version 1 **without** running V1, so its data stays. `FlywayBaselineGuard` stops startup if a non-empty database is not an Agafari database. |
| test | on, no baseline | Built from the migrations on an empty database (Testcontainers) |
| demo (H2) | off | Built from the entities (`create-drop`); PostgreSQL migrations are not used |
| prod | on, `baseline-on-migrate: false` | An **empty** database is built from the migrations; Hibernate only validates it (`ddl-auto: validate`). A non-empty database without Flyway history is refused and left unchanged. Adopting one is a deliberate, rehearsed step after a backup: `SPRING_FLYWAY_BASELINE_ON_MIGRATE=true` for one start only (AGF-S1-08B). |

**Ordering and upgrades:**

- Files are applied in version order: `V1__baseline.sql`, then `V2__…`, `V3__…`. Each runs once per database and is recorded in `flyway_schema_history`.
- **Never edit or delete a migration that a shared database (CI excepted) has applied.** Every schema change is a new, forward-only `V{n+1}__description.sql`, written so it also works on a database that was baselined at version 1 (same columns, see `ExistingDatabaseUpgradeTest`).
- Entity changes must ship with a migration in the same commit; otherwise startup fails validation (by design).
- Current versions: **V1** baseline (Decision A), **V2** menu-type seed (AGF-S1-09: the nine PO-1 types, insert-only, case-insensitive). **V3** restaurant location link (AGF-S2-12: nullable `business.location_url VARCHAR(2048)`, existing rows get NULL); **V4** restaurant country (AGF-S2-12 CR1: `business.country VARCHAR(2) NOT NULL DEFAULT 'ET'`, existing rows become ET); **V5** restaurant time zone (AGF-S2-26: `business.time_zone VARCHAR(64) NOT NULL DEFAULT 'Africa/Addis_Ababa'`); **V6** Amharic translations (AGF-S2-23: nullable `name_am` on menu, category and menu_item, `description_am` on menu_item); **V7** specials (AGF-S2-25: `special` table, one per dish, deleted with the dish; a trigger refuses a special whose restaurant differs from its dish's); **V24** guest menu palettes (AGF-S2-41: `business_menu_palette` table, at most one row per restaurant, deleted with it; no row means Agafari Classic); **V26** indexes and data rules (AGF-S2-64: indexes for menus, categories, dishes and audit lookups; one row per restaurant and day in `business_hours`; no negative dish price; two foreign keys on plan changes). V26 stops, with nothing changed, if existing rows break a rule.
- V1 is **provisional**: it is the schema Hibernate builds from today's entities. Until a shared non-development database exists it may still be corrected; after that it is frozen.
- To start over locally, drop and recreate the development database; Flyway rebuilds it from V1.

## Deployment order

1. Set every required variable on the hosting provider **before** deploying a build that contains this change. Otherwise the service will not start.
2. Deploy.
3. Verify the deployment: health endpoint, login, and an item image upload.

## Frontend note

The frontend (`JemawMenus`) has no secrets. Every variable prefixed with `VITE_` is compiled into the public JavaScript bundle and must never contain a credential.

## Secret scanning (AGF-S1-02)

- CI runs [gitleaks](https://github.com/gitleaks/gitleaks) 8.30.1 over the **full Git history** on every push and pull request (`secret-scan` job). Any new finding fails the build; output is redacted.
- `.gitleaks.toml` extends the default rules. Its allowlist covers only explicit placeholders (`change-me-…`, `test-only-…`, `${ENV_VAR}`).
- `.gitleaksignore` lists the **known historical** R2 credential findings by fingerprint only. They are ignored so CI can block new leaks, but they remain exposed until rotated. Don't add entries without security review.
- Optional local pre-commit check (requires a local gitleaks install):

  ```bash
  printf '#!/bin/sh\nexec gitleaks git --pre-commit --staged --redact --no-banner\n' > .git/hooks/pre-commit
  chmod +x .git/hooks/pre-commit
  ```

If a scan fails: don't push. Remove the secret from the commit (amend or rewrite the unpushed commits) and treat the credential as compromised. If it was already pushed, rotate it immediately.
