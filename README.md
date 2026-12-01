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
- 저장 디렉터리는 프로세스 하나가 소유합니다. 파일 잠금과 디렉터리 동기화를 지원하는 로컬 파일시스템에서 실행합니다. 백업 시에는 같은 시점의 `.pack`과 `.idx`를 함께 보관합니다.

엔진의 진입점은 `BlockStore.append`, `read`, `readRange`입니다. `BlockRange.lengths`로 경계를 얻고 `writeTo(OutputStream)`으로 전체 범위를 순차 전송할 수 있습니다.
