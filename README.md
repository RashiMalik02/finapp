# FinApp: Banking Backend API

A REST API for a small digital bank, built with Spring Boot. It handles registration, JWT login, savings accounts, deposits, withdrawals and transfers, and an audit view for compliance staff. It also calls three outside services: MySQL for data, AWS S3 for file storage and Gmail SMTP for transactional email.

Every push is built in CI. A push to `main` deploys automatically to an AWS EC2 instance running Docker.

```text
                    ┌──────────────────────── Spring Boot 4 (Java 21) ────────────────────────┐
  Client ──HTTPS──► │ AuthFilter (JWT) ─► SecurityFilterChain ─► @PreAuthorize (role checks)  │
  Bearer <jwt>      │        │                                                                 │
                    │        ▼                                                                 │
                    │  Controllers ─► Services ─► Spring Data JPA ───────────────► MySQL       │
                    │                    │                                                     │
                    │                    ├─► S3Service ─────────────────────────► AWS S3       │
                    │                    └─► NotificationService (@Async) ─► Thymeleaf ─► SMTP │
                    └──────────────────────────────────────────────────────────────────────────┘

  git push ─► GitHub Actions ─► validate (mvn package on every branch)
                             └► deploy (main only) ─► SSH to EC2 ─► git pull ─► docker compose up --build
```

## Tech stack

| Layer | Tech |
|---|---|
| Language / framework | Java 21, Spring Boot 4 (Web MVC, Data JPA, Security, Validation, Mail) |
| Auth | Stateless JWT (jjwt, HMAC-SHA256), BCrypt password hashing, role-based access with `@PreAuthorize` |
| Database | MySQL via Spring Data JPA / Hibernate |
| File storage | AWS SDK v2 for S3 (profile pictures) |
| Email | Spring Mail + Thymeleaf HTML templates, sent asynchronously |
| Mapping | ModelMapper (entity → DTO, so entities never leak to the API) |
| Testing | JUnit 5, Mockito, AssertJ |
| Packaging | Multi-stage Dockerfile (JDK build stage → slim JRE runtime image), Docker Compose |
| CI/CD | GitHub Actions: build validation on every branch, auto-deploy to EC2 on `main` |

## Features

### Authentication and access control
- **Stateless JWT auth.** `AuthFilter` (a `OncePerRequestFilter`) reads the `Bearer` token, checks the signature and expiry, and loads the user into the `SecurityContext`. No server-side sessions.
- **Three roles: `CUSTOMER`, `AUDITOR` and `ADMIN`.** Each is enforced per endpoint with `@PreAuthorize`. Self-registration always creates a `CUSTOMER`, so nobody can sign themselves up as an admin.
- **Ownership checks on money movement.** You can only deposit to, withdraw from, transfer out of, view history for or close an account you own, and transfers can't touch a closed account.
- **Consistent JSON errors.** 401, 403 and validation failures (400, listing every invalid field) all come back as JSON. Unexpected 500 errors are logged on the server and return a generic message, so internal details never reach the client.
- **Login errors don't reveal accounts.** An unknown email and a wrong password get the same `Invalid email or password` response.
- **Password reset flow.** A 5-character code from `SecureRandom` is guaranteed unique, expires after 5 hours, is deleted once used, and replaces any earlier code for the same user.

### Accounts and transactions
- **Automatic account.** Registering creates a savings account with a unique 10-digit account number.
- **Deposits, withdrawals and transfers.** Each runs inside a `@Transactional` method, so a failed transfer rolls back both balance updates. Amounts use `BigDecimal` with `precision 19, scale 2`, never floating point, and must be positive with at most 2 decimal places.
- **Safe under concurrent requests.** Account rows are locked with `SELECT … FOR UPDATE` (`PESSIMISTIC_WRITE`) before a balance changes, so two simultaneous withdrawals can't both read the same balance and overwrite each other. A transfer locks its two accounts in a fixed order (by account number), so two opposite transfers can't deadlock.
- **Business rules as typed exceptions.** For example, `InsufficientBalanceException` and `InvalidTransactionException`. A global `@ControllerAdvice` maps each one to an HTTP status in a uniform `Response<T>` envelope.
- **Account closure.** Only the owner can close an account, and only when its balance is zero. The account is soft-closed (status `CLOSED` plus a `closedAt` timestamp) so the audit trail stays intact.
- **Paginated transaction history** for the account owner, newest first, with page metadata in the response.

### Integrations
- **AWS S3.** Profile pictures upload under UUID keys, and the old object is deleted when a picture is replaced.
- **Email notifications.** Seven Thymeleaf HTML templates: welcome, account created, credit alert, debit alert, password reset, password changed and reset confirmation. Mail is sent with `@Async` so a slow SMTP server never blocks the API response, and each sent email is logged to a `notifications` table.
- **Audit dashboard.** `ADMIN` and `AUDITOR` users can see system totals and look up any user, account or transaction.

## API

All routes except `/api/auth/**` require `Authorization: Bearer <token>`.

| Method | Path | Access | What it does |
|---|---|---|---|
| POST | `/api/auth/register` | Public | Create user + savings account, send welcome emails |
| POST | `/api/auth/login` | Public | Returns a JWT and the user's roles |
| POST | `/api/auth/forgot-password` | Public | Email a one-time reset code |
| POST | `/api/auth/reset-password` | Public | Set a new password using the code |
| GET | `/api/users/me` | Any user | Current user's profile |
| PUT | `/api/users/update-password` | Any user | Change password (old password required) |
| PUT | `/api/users/profile-picture` | Any user | Upload profile picture to S3 (multipart `file`) |
| GET | `/api/users?page=&size=` | ADMIN | Paginated list of all users |
| GET | `/api/accounts/me` | Any user | Your accounts |
| GET | `/api/accounts/verify?accountNumber=` | Any user | Check an account exists before a transfer |
| DELETE | `/api/accounts/close/{accountNumber}` | Owner | Close a zero-balance account |
| POST | `/api/transactions` | Owner of `accountNumber` | `DEPOSIT`, `WITHDRAWAL` or `TRANSFER` |
| GET | `/api/transactions/{accountNumber}?page=&size=` | Owner | Paginated history for your account |
| GET | `/api/audit/totals` | ADMIN, AUDITOR | Count of users, accounts, transactions |
| GET | `/api/audit/users?email=` | ADMIN, AUDITOR | Look up a user |
| GET | `/api/audit/accounts?accountNumber=` | ADMIN, AUDITOR | Look up an account |
| GET | `/api/audit/transactions/by-account?accountNumber=` | ADMIN, AUDITOR | All transactions for an account |
| GET | `/api/audit/transactions/by-id?transactionId=` | ADMIN, AUDITOR | One transaction |
| GET/POST/PUT/DELETE | `/api/roles` | ADMIN | Manage roles |

### Example: transfer

```bash
TOKEN=$(curl -s localhost:8090/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"email":"asha@example.com","password":"secret123"}' | jq -r .data.token)

curl localhost:8090/api/transactions \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"transactionType":"TRANSFER","amount":250.00,
       "accountNumber":"2412345678","destinationAccountNumber":"2487654321",
       "description":"rent split"}'
```

Every response uses the same envelope:

```json
{ "statusCode": 200, "message": "Transaction successfull!!", "data": null, "meta": null }
```

## Tests

`TransactionServiceImplTest` covers the money-movement rules with Mockito, without needing a database:

- You can't withdraw from, or transfer out of, an account you don't own.
- A transfer moves the exact amount, and the receiver's email shows the receiver's own balance.
- Overdrafts, zero or negative amounts, and transfers to the same account are rejected.
- Closed accounts can't send or receive.
- Balance updates go through the locking query.

```bash
./mvnw test -Dtest='!FinappApplicationTests' -Dsurefire.failIfNoSpecifiedTests=false
```

## Project structure

The code is organized by feature, not by layer. Each feature has its own controller, service, repo, entity and DTOs:

```text
src/main/java/com/finapp/finapp/
├── auth_users/        registration, login, password reset, user profile
├── account/           account creation, lookup, closure
├── transactions/      deposit / withdrawal / transfer + history
├── audit_dashboard/   read-only views for ADMIN and AUDITOR
├── notification/      async HTML email + notification log
├── role/              role management
├── aws/               S3 client config + upload/delete
├── security/          JWT filter, token service, security chain, CORS
├── exceptions/        typed exceptions + global handler
└── res/               Response<T> envelope
src/main/resources/templates/   7 Thymeleaf email templates
```

## Running it

### 1. Configure

Create a `.env` file in the project root. Spring loads it through `spring.config.import`, and Docker Compose passes it to the container:

```properties
PROD_DB_URL=jdbc:mysql://localhost:3306/finapp
PROD_DB_USERNAME=root
PROD_DB_PASSWORD=...

JWT_SECRET=<at least 32 random characters>
JWT_EXPIRATION_TIME=86400000        # ms (24h)

MAIL_USER=you@gmail.com
MAIL_PASS=<gmail app password>

AWS_ACCESS_KEY=...
AWS_SECRET_KEY=...
AWS_BUCKET_NAME=...
```

Hibernate creates the tables on first start (`ddl-auto=update`). Then seed the roles once:

```sql
INSERT INTO roles (name) VALUES ('CUSTOMER'), ('AUDITOR'), ('ADMIN');
```

### 2a. Run with Docker

```bash
docker compose up --build        # API on http://localhost:8090
```

### 2b. Run with Maven

```bash
./mvnw spring-boot:run
```

## CI/CD

Two GitHub Actions workflows live in [`.github/workflows/`](.github/workflows):

- **`validate.yml`** runs on a push to any branch. It sets up JDK 21 with a Maven cache, runs the unit tests and builds the jar, so broken code never reaches `main`.
- **`deploy.yml`** runs on a push to `main`. It SSHes into the EC2 host (the host and key are stored as GitHub secrets), pulls the latest code and runs `docker compose up --build -d`. The multi-stage Dockerfile builds the jar in a JDK image and ships only the JRE image to keep the runtime small.

Development happens on `dev` and reaches `main` through pull requests, which triggers the deploy.

> **Deployment status:** this ran on an AWS EC2 instance until the free-tier credits ran out. The pipeline and Dockerfile are unchanged, so pointing `SSH_HOST` at any Docker host with a `.env` file brings it back.
