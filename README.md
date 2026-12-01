# PackStorage

PackStorage는 키별로 바이트 블록을 순서대로 저장하는 Kotlin/JVM 저장소입니다. `storage`는 임베디드 라이브러리이며 `server`는 같은 엔진을 바이너리 HTTP로 제공합니다. 호출자가 키의 의미와 블록 인코딩을 정합니다.

## 실행

JDK 21에서 다음 명령을 실행합니다.

```sh
./gradlew test :server:bootJar
java -jar server/build/libs/server-0.1.0.jar --packstorage.directory=./blocks
```

기본 포트는 8080입니다. 다음 예제는 입력 파일을 블록 0으로 저장하고 원래 바이트를 읽습니다.

```sh
curl --fail -X PUT -H 'Content-Type: application/octet-stream' \
  --data-binary @input.bin 'http://localhost:8080/v1/blocks/0?key=example'
curl --fail 'http://localhost:8080/v1/blocks/0?key=example' -o output.bin
cmp input.bin output.bin
```

| 요청 | 동작 |
| --- | --- |
| `PUT /v1/blocks/{number}?key=…` | 새 블록은 201, 이미 기록된 동일 바이트의 재시도는 204입니다. 번호가 건너뛰거나 기존 내용과 다르면 409입니다. |
| `GET /v1/blocks/{number}?key=…` | 본문에 블록 원본을 반환합니다. |
| `GET /v1/blocks?key=…&first=0&count=3` | 요청한 개수만큼 4바이트 big-endian 길이를 먼저 쓰고, 같은 순서로 블록 본문을 이어 씁니다. 블록당 길이 0도 유효합니다. |

블록 번호는 키마다 0부터 시작합니다. 키는 비어 있지 않은 UTF-8 문자열이며 쿼리 매개변수로 URL 인코딩합니다. 범위에 아직 기록되지 않은 블록이 있으면 전체 요청에 404를 반환합니다. HTTP 업로드 한도는 기본 16MiB이며 `--packstorage.max-block-bytes`로 변경할 수 있습니다. 한 번의 범위 요청은 최대 65,536블록입니다.

## 디스크 형식과 내구성

키의 UTF-8 바이트를 SHA-256으로 해시해 디렉터리 이름으로 사용합니다. 세그먼트당 블록 수는 1,024개입니다. 이 값과 아래 형식은 디스크 포맷의 일부입니다.

- `N.pack`에는 세그먼트 N의 블록 본문이 연속해서 들어갑니다.
- `N.idx`는 블록마다 끝 오프셋과 그 비트 반전값을 64비트 big-endian 정수로 기록합니다. 시작 위치는 이전 블록의 끝이며 첫 블록은 바이트 0에서 시작합니다.
- 쓰기는 키별로 직렬화합니다. 본문을 동기화한 다음 인덱스를 동기화하고 블록 번호를 공개합니다. 도중에 끊긴 쓰기는 키를 다시 열 때 마지막 유효 레코드까지 복구합니다. 인덱스가 가리키는 본문이 유실됐으면 오류를 반환합니다.
- 쓰는 세그먼트에는 메모리 오프셋 배열을 쓰고, 완성된 인덱스는 읽기 전용으로 매핑합니다. 일반 블록 읽기는 파일 위치를 지정하고 범위 읽기는 세그먼트당 한 번 열어 순차 전송합니다.
- 완성된 본문의 단건 읽기에도 mmap을 쓰려면 서버에 `--packstorage.sealed-reads=MMAP`을 전달합니다. 임베디드 사용 시 `BlockStore(path, SealedReadMode.MMAP)`으로 선택합니다. 요청한 부분만 최대 1GiB 단위로 매핑하며 블록이 두 매핑에 걸쳐도 원본 바이트를 반환합니다. 기본값은 `POSITIONAL`입니다.
- 저장 디렉터리는 프로세스 하나가 소유합니다. 파일 잠금과 디렉터리 동기화를 지원하는 로컬 파일시스템에서 실행합니다. 백업 시에는 같은 시점의 `.pack`과 `.idx`를 함께 보관합니다.

엔진의 진입점은 `BlockStore.append`, `read`, `readRange`입니다. `BlockRange.lengths`로 경계를 얻고 `writeTo(OutputStream)`으로 전체 범위를 순차 전송할 수 있습니다.

## 시각으로 블록 찾기

호출자용 선택 모듈 `time-index`는 키 하나의 시각 구간을 블록 번호에 연결합니다. 서버와 저장 엔진은 이 모듈에 의존하지 않습니다. 시각 구간은 UTC 초 단위이며 시작을 포함하고 끝을 제외합니다.

```kotlin
val timeline = TimeBlockIndex()
timeline.record(BlockWindow(blockNo = 7, start = firstEpochSecond, endExclusive = lastEpochSecond + 1))
val number = timeline.find(Instant.parse("2026-12-01T09:00:00+09:00"))
val bytes = number?.let { store.read(key, it) }
```

호출자는 업로드할 번호와 시각 구간을 자신의 영속 카탈로그에 보관합니다. PUT이 201 또는 204로 완료되면 해당 항목을 확정하고 인덱스에 반영합니다. 재시작하면 확정된 구간을 번호순으로 재생하고, 미확정 업로드는 같은 번호와 본문으로 재시도합니다.

시작 또는 끝이 속한 1,000초 슬롯으로 후보 블록을 직접 찾습니다. 긴 수집 공백이 블록 내부에 있는 경우 그 중간 슬롯은 정렬된 구간을 이진 탐색합니다. 결과는 요청 시각을 감싸는 블록 번호입니다. 해당 초에 실제 레코드가 있는지는 호출자가 본문에서 확인합니다.

## 읽기 벤치마크

```sh
./gradlew :benchmarks:run --args='526 8 4096 20000'
./gradlew :benchmarks:run --args='1 1024 4096 20000 MMAP'
```

인자는 순서대로 키 개수, 키당 초기 블록 수, 블록당 바이트 수, 임의 조회 횟수, 선택적 본문 읽기 모드입니다. 키당 1,024개 이상 기록하면 완성 세그먼트에서 두 모드를 비교할 수 있습니다. 벤치마크는 임시 디렉터리에 합성 데이터를 쓰고 종료 시 정리합니다. 측정 항목은 워밍업 후 엔진의 임의 읽기 p50·p99, 연속 범위 전송 처리량, 동시 append 중의 임의 읽기 p50·p99입니다. 별도의 16MiB 파일에서 같은 오프셋과 크기로 열린 채널의 위치 지정 읽기와 본문 mmap의 복사 비용도 비교합니다. HTTP 전송 및 콜드 디스크 지연은 별도의 측정이 필요합니다.
