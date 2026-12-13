# interior-api

인테리어 추천 서비스의 백엔드 API. 기준 상품(예: 식탁)을 고르면 품목 연결표에 따라
어울리는 상품을 추천 이유와 함께 돌려주고, 방·추구미 사진을 분석해 가구 세트를 짜 주며,
보드·핀·팔로우, 장바구니·주문·결제, 리뷰, 쇼핑 도우미(Claude)까지 담당한다.

함께 쓰는 저장소 (같은 상위 폴더에 둔다):

| 저장소 | 역할 |
|---|---|
| `interior-api` (이 저장소) | Spring Boot API 서버 |
| `interior-data` | 상품 카탈로그·CLIP 임베딩 파이프라인, 사진 분석 워커(`room_worker.py`) |
| `interior-web` | Next.js 웹 |

## 모듈 구조 (헥사고날)

```
core/domain               도메인 규칙. Spring 의존 없음
                          (recommendation, analysis, board, member, shopping, curation, guide, assistant)
core/application          port.in(UseCase) / port.out(저장소·외부) / service(UseCase 구현)
adapter/in-web            REST 컨트롤러, DTO, ProblemDetail 에러 응답, 로그인·세션·내부 API 보안
adapter/out-persistence   PostgreSQL (JDBC 카탈로그 + JPA), Flyway 마이그레이션
adapter/out-embedding     미리 계산한 CLIP 이미지 벡터로 유사도 계산
adapter/out-storage       업로드 사진 저장 (EXIF 제거, WebP 읽기)
adapter/out-queue         사진 분석 작업 큐 (Redis Streams, 파이썬 워커가 소비)
adapter/out-mail          이메일 인증 코드 발송 (SMTP 없으면 로그로 출력)
adapter/out-security      비밀번호·인증 코드 해시 (BCrypt)
adapter/out-oauth         간편 로그인 제공자 호출 (카카오 연결 끊기)
adapter/out-llm           쇼핑 도우미용 Claude Messages API (도구 사용)
adapter/out-payment       토스페이먼츠 결제 승인·취소
bootstrap                 실행 모듈. 어댑터 조립, 설정, 빈 등록
```

의존 방향은 `bootstrap → adapter → application → domain` 하나뿐이고, Gradle 모듈로 나눠서
반대 방향 의존은 컴파일 단계에서 막힌다. 공통 빌드 설정은 `buildSrc`의 컨벤션 플러그인(`interior.*`)에 있다.

기술 스택: Kotlin 2.4, Java 21(가상 스레드), Spring Boot 4 (Spring MVC, Jackson 3), PostgreSQL 16(pgvector 이미지),
Redis 7, Flyway, Gradle 9.

## 주요 API

모두 `/api/v1` 아래에 있다. 워커·내보내기 스크립트 전용은 `/internal` (`INTERIOR_INTERNAL_TOKEN` 필요).

| 영역 | 경로 |
|---|---|
| 상품·추천 | `/products`, `/products/{itemId}/similar`, `/recommendations`, `/products/trending`, `/homes`(첫 화면) |
| 사진 분석 | `/room-analyses` (방·추구미 사진 업로드, 결과, 세트, 비슷한 가구) |
| 보드·핀 | `/me/boards`, `/boards`(공개 보드), `/pins`, `/me/following/boards`, `/me/saved-photos` |
| 내 공간 | `/me/spaces`, `/me/taste/compare` |
| 회원·로그인 | `/auth`(이메일·카카오·구글), `/auth/web`, `/me`, `/me/login-methods`, `/members`, `/me/follows` |
| 쇼핑 | `/me/cart`, `/me/orders`(토스 결제 승인·취소), `/me/bookmarks`, `/brands` |
| 리뷰 | `/products/{itemId}/reviews`, `/me/product-reviews`, `/me/reviews`, `/reviewers`, `/me/reviewer-taste` |
| 큐레이션 | `/looks` |
| 쇼핑 도우미 | `/assistant/chat`, `/me/assistant/conversations` |

## 규칙

- 도메인에는 `@Component`, `@Service`, `@Transactional` 같은 Spring 의존을 두지 않는다.
  (JPA 어노테이션은 메타데이터로 허용: 도메인 엔티티를 JPA 엔티티로 그대로 매핑)
- setter 대신 의미 있는 메서드: `colorOverlapRatio()`, `sharesStyleWith()`, `belongsTo()`
- 모든 `application.service`는 `port.in` UseCase를 구현한다.
- `port.out` 저장소는 Spring Data `Repository<T, ID>` 마커만 확장한다 (CrudRepository/JpaRepository 금지).
- 테스트는 UseCase 인터페이스 기준 + Fake 포트로 작성한다.
- 점수 가중치는 `CompatibilityWeights` 한 곳에서 관리하고, 평가(eval_fit_rules.py)로 확인한 뒤에만 바꾼다.

## 실행

### 빠른 실행: Docker 로 한 번에 (팀원 셋업)

git에는 코드와 DB 스키마(Flyway)만 있다. **데이터는 git에 없으니** 아래 세 파일을 따로 받는다 (공유 드라이브 등).

| 파일 | 내용 | 놓는 곳 |
|---|---|---|
| `interior-db.dump` | DB 전체 (상품·회원·보드·주문·리뷰…). 회원 데이터가 들어 있으니 외부 공유·커밋 금지 | `interior-api/data/interior-db.dump` |
| `interior-data-out.tar.gz` | 상품 CSV, CLIP 임베딩, 리뷰어·데모 계정, 취향 모델 | `interior-data/` 안에서 풀기 → `interior-data/out/...` |
| `photos.tar.gz` | 업로드된 사진 | `interior-api/` 안에서 풀기 → `interior-api/data/photos` |

필요한 것: Docker Desktop (Compose v2.24 이상). JDK·Node 는 없어도 된다.

```bash
# 1) 세 저장소를 같은 상위 폴더에 받는다
git clone https://github.com/jangsoyoon/interior-api.git
git clone https://github.com/jangsoyoon/interior-data.git
git clone https://github.com/jangsoyoon/interior-web.git

# 2) 데이터 파일 놓기
tar xzf interior-data-out.tar.gz -C interior-data
tar xzf photos.tar.gz -C interior-api
mv interior-db.dump interior-api/data/

# 3) .env: POSTGRES_PASSWORD 만 아무 값으로 채우면 된다 (API 키는 선택)
cd interior-api
cp .env.example .env

# 4) 한 번에 띄우기: DB·Redis·서버·사진 분석 워커·웹
docker compose up --build
```

- 다 뜨면 **http://localhost:8101** (API는 :8102). 첫 빌드는 몇 분 걸린다.
- DB 볼륨을 처음 만들 때 `data/interior-db.dump` 를 자동으로 복원한다 (`scripts/db-init`). 덤프가 없으면 빈 DB로 뜨고 Flyway가 스키마만 만든다.
- 데이터 폴더는 컨테이너 안 고정 경로로 연결되므로 `.env` 의 `INTERIOR_*_DIR` 경로는 compose 에서는 쓰이지 않는다.
- 팀이 같이 쓰는 키 값은 공유 시트(`.env` 목록)를 보고 각 저장소의 `.env` 에 넣는다.
- API 키(`ANTHROPIC_API_KEY`, `TOSS_SECRET_KEY`, 카카오·구글·메일)는 git으로 주고받지 않는다. 비워 두면 그 기능만 꺼진다.
  웹의 공개 키(`NEXT_PUBLIC_TOSS_CLIENT_KEY` 등)는 `interior-web/.env.local` 에 넣고 다시 `--build`.
- 사진 분석 워커(`worker`, 파이썬)도 같이 뜬다. 서버와 같은 `.env` 의 `ANTHROPIC_API_KEY`·`INTERIOR_INTERNAL_TOKEN` 을 쓰고, CLIP 가중치는 이미지에 들어 있다(첫 빌드가 더 오래 걸리고 이미지는 약 2GB). 새 사진 분석은 이 워커가 처리한다. 워커 없이 띄우려면 `docker compose up --build postgres redis api web`. `scripts/dev.sh` 의 워커와 동시에 켜면 둘이 작업을 나눠 가지니 하나만 켠다.
- 처음부터 다시: `docker compose down -v` (DB 볼륨 삭제) 후 `docker compose up --build`.
- 8101·8102 가 이미 쓰이면: `WEB_PORT=8111 API_PORT=8112 docker compose up --build`.
- `./scripts/dev.sh`(로컬 개발: 서버 :8080, 웹 :3000)와는 포트가 겹치지 않지만 DB·Redis 를 같이 쓰고 워커가 작업을 나눠 가지니 하나만 켠다 (`docker compose stop api worker web`).
- 덤프 만들기 (데이터를 주는 쪽): `docker compose exec -T postgres pg_dump -U interior -d interior -Fc > interior-db.dump`

### 개발 준비 (서버·웹을 로컬로 띄워 코드를 고칠 때)

1. JDK 21, Node 20.9+, Docker. 세 저장소가 같은 상위 폴더에 있어야 한다
2. `.env.example`을 `.env`로 복사하고 값을 채운다 (`.env`는 커밋하지 않는다)
   - 필수: `POSTGRES_PASSWORD`, `DB_PASSWORD` (같은 값)
   - 데이터 경로: `INTERIOR_SEED_DIR`, `INTERIOR_EMBEDDING_DIR` 등 (`.env.example` 의 예시처럼 내 컴퓨터 절대 경로)
   - 선택: `ANTHROPIC_API_KEY`(쇼핑 도우미), `TOSS_SECRET_KEY`(결제), `INTERIOR_KAKAO_*`·`INTERIOR_GOOGLE_CLIENT_IDS`(간편 로그인),
     `INTERIOR_MAIL_*`(SMTP), `INTERIOR_INTERNAL_TOKEN`(워커용 내부 API)
   - `INTERIOR_INTERNAL_TOKEN`: 사진 분석 워커가 결과를 `/internal` API로 보낼 때 쓰는 비밀 값. 비우면 서버가 거절해서
     분석 결과가 반영되지 않는다. 각자 아무 긴 문자열로 정하고 **`interior-data/.env` 에도 같은 값**을 넣는다 (팀 공유 불필요)
   - 선택 값이 비어 있으면 해당 기능만 꺼진 상태로 뜬다. 전체 목록은 `bootstrap/src/main/resources/application.yml`

### 개발할 때 (서버·웹을 로컬로)

```bash
./scripts/dev.sh              # DB·Redis → 서버(:8080) → 사진 분석 워커 → 웹(:3000)
./scripts/dev.sh --no-web     # 웹 없이
./scripts/dev.sh --no-worker  # 워커 없이
./scripts/dev.sh --qwen       # 워커를 로컬 Qwen 으로 (Claude API 키 없이)
```

서버는 `devlogin` 프로필로 뜨고 로그는 `bootrun.log`에 남는다. Ctrl+C 한 번이면 모두 꺼지고,
DB·Redis 컨테이너는 `docker compose stop`으로 따로 끈다.

### 따로 띄우기

```bash
docker compose up -d postgres redis   # PostgreSQL :8103, Redis :8104 (서버·웹 컨테이너는 빼고)
set -a; . ./.env; set +a
./gradlew :bootstrap:bootRun
```

DB 스키마는 서버가 뜰 때 Flyway가 맞춘다 (`adapter/out-persistence/src/main/resources/db/migration`).

### 테스트

```bash
./gradlew :core:domain:test :core:application:test   # DB 없이 (도메인 + UseCase, Fake 포트)
./gradlew test                                       # 전체 (영속성 테스트는 Testcontainers라 Docker 필요)
```
