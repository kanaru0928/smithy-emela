# HTTP クライアント仕様（restJson1）

[対象の 7 プロトコル](generation.md#生成対象と設定)のうち、この文書は [AWS restJson1](https://smithy.io/2.0/aws/protocols/aws-restjson1-protocol.html) の送受信を扱う。[認証と署名](design.md#認証)はプロトコルの選択と分けて扱う。

## 生成条件

[生成対象と設定](generation.md#生成対象と設定)に従う。サービスが restJson1 を宣言していれば `service` の指定だけでクライアントを生成する。[http.smithy](examples/users/http.smithy) にはプロトコル宣言がないため、[smithy-build.json](examples/users/smithy-build.json) で `"protocol": "aws.protocols#restJson1"` を指定する。これは利用者がサーバーの通信仕様を把握している場合だけ使う。

[users.smithy](examples/users/users.smithy) は同じサービスの契約だけを示す別入力。両モデルを同時に組み立てない。クライアント生成時は全操作に `@http` が必要で、不足時は操作 ID を示して生成を止める。

## 汎用 HTTP ライブラリとの境界

[独立した HTTP ライブラリ](design.md#配布と依存関係)には、メソッド、URL、ヘッダー、本文を渡す。応答はステータス、ヘッダー、本文を返す。本文は送受信ともバイト列として扱い、文字コードを仮定しない。4xx と 5xx も通常の HTTP 応答として返し、応答を取得できなかった場合は通信失敗として扱う。

Smithy 側で操作のバインディング、本文の形式、認証方式を解決する。汎用ライブラリには shape ID、AWS の認証情報取得、署名、モデルエラーの判定を持ち込まない。例えば JSON は SDK 側で UTF-8 に変換し、CBOR はバイト列のまま渡す。

以下の `HttpTransport` と `FetchTransport` は呼び出し例の仮称。汎用ライブラリのリポジトリ名、公開 API、実行環境別の実装はまだ決定していない。

## 接続先の渡し方

サービスモジュールに `pub type UserServiceClientConfig(endpoint: String)` を定義する。`UserServiceClient` は `config` フィールドを持ち、`init(config: UserServiceClientConfig) { Self(config: config) }` で初期化する。接続先はアプリケーションが実行時に渡す。環境変数の読取りや認証情報の埋め込みは生成処理に含めない。

```emel
import UserService.{UserServiceClient, UserServiceClientConfig}
# FetchTransport は汎用 HTTP ライブラリから import する
import UserServiceTypes.{UserNotFound, ClientError}

# get_user_name と同じモジュールでの呼び出し例
fn live() -> String fails UserNotFound | ClientError {
  config = UserServiceClientConfig(endpoint: "https://example.test/api")
  with FetchTransport, UserServiceClient(config: config) {
    get_user_name("123")
  }
}
```

アプリケーションは `uses { UserService }` を宣言し、通信は handler 内の `HttpTransport` に委譲する。テスト用の `MockUserService` は `HttpTransport` を要求しない。

## 一往復の契約

| 項目 | GetUser の例 |
| --- | --- |
| 設定値 | `https://example.test/api/` |
| 入力 | `GetUserInput(id: "a/b c")` |
| 送信 | `GET https://example.test/api/users/a%2Fb%20c`。本文は空、id はパスのみ |
| 200 | `{"user":{"id":"a/b c","name":"Kanaru"}}` → `GetUserOutput`。email は `None` |
| 404 と `X-Amzn-Errortype: UserNotFound` | `{"message":"User not found"}` → `fail UserNotFound(message: "User not found")` |
| 200 で user 欠落、壊れた JSON、未定義の 503、接続失敗 | `fail ClientError(...)`。成功値として返さない |

### リクエスト

- [HttpBindingIndex](https://github.com/smithy-lang/smithy/blob/1.75.1/smithy-model/src/main/java/software/amazon/smithy/model/knowledge/HttpBindingIndex.java) の `getRequestBindings` と `getResponseBindings` で入出力と各エラーの転送先を決める。操作のメソッド、URI、成功コードを IR に残す。
- endpoint はホストを含む絶対 HTTP(S) URL。既存のパスを保持し、結合境界だけをスラッシュ 1 つにする。ユーザー情報、クエリ、フラグメント付きの接続先や空のラベルは送信前に失敗させる。
- [Smithy HTTP bindings](https://smithy.io/2.0/spec/http-bindings.html) に従い、ラベルを UTF-8 で符号化する。非予約文字以外を %HH にし、貪欲ラベルの `/` だけは維持する。クエリは固定部分を保持し、動的な名前と値を個別に符号化する。リストは同一キーを入力順に繰り返す。
- ヘッダー名は大小文字を区別せず、値に CR/LF を許さない。パス、クエリ、ヘッダーに割り当てた値は本文から除く。`@httpPayload` があるときはその値だけを使い、文字列は UTF-8、blob は生バイト列、構造体は JSON とする。通常の document メンバーは JSON オブジェクトにまとめる。JSON 本文がある場合だけ既定の Content-Type を `application/json` にする。
- キーは `@jsonName` を優先し、それ以外は Smithy の元の名前を使う。列挙型は元の値、union はキー 1 個のオブジェクト。日時は明示された形式を優先し、既定は JSON 本文で epoch-seconds、パスとクエリで date-time、ヘッダーで http-date とする。未知のオブジェクトキーは読み飛ばす。非有限の浮動小数点数は JSON 文字列 `NaN`、`Infinity`、`-Infinity` を使う。自動 derive だけで表現できない変換は個別に生成する。

### 対応するバインディング

| 場所 | 対象と規則 |
| --- | --- |
| メソッド | GET、HEAD、POST、PUT、PATCH、DELETE、OPTIONS |
| パス | `httpLabel` は通常・貪欲の両方に対応。空、欠落、パス階層を変える単独の `.` や `..` セグメントは送信前に拒否 |
| クエリ | `httpQuery`、`httpQueryParams`。明示的な固定キーと個別指定を map より優先。map はキー昇順で送信 |
| ヘッダー | `httpHeader`、`httpPrefixHeaders`。リスト値の引用・分割、日付のカンマは [HTTP bindings の規則](https://smithy.io/2.0/spec/http-bindings.html#httpheader-trait) に従う |
| 本文 | document バインディング、`httpPayload` の string、structure、union、document、blob。blob は直接の payload なら生バイト列、JSON 内では Base64 |
| 応答コード | `httpResponseCode` は実際の整数ステータスを使う |

ヘルパーはサービスモジュール内の非公開関数として生成する。操作のリクエスト構築、応答の復号、失敗の変換を分け、HTTP handler は構築済みの Request を `HttpTransport` の send に一度だけ渡す。各 helper の生成は shape ID と変換方向ごとに一度とし、再帰参照をインライン展開しない。

### 応答と失敗

- 2xx を成功として扱う。`@http` の code は通常の成功コード。レスポンスのステータス、ヘッダー、本文をそれぞれ復号する。Unit 出力の空本文では JSON パーサーを呼ばない。本文必須メンバーの欠落、型違い、非 JSON は ClientError。
- 非 2xx は [restJson1 のエラー識別規則](https://smithy.io/2.0/aws/protocols/aws-restjson1-protocol.html#operation-error-serialization) に基づき、`X-Amzn-Errortype`、JSON の `__type`、`code` の順に最初の非空文字列を使う。最初の `:` 以降を除き、次に最初の `#` 以前を除く。`example.users#UserNotFound:details` は `UserNotFound` になる。
- 操作固有とサービス共通のエラーを shape ID で重複排除し、元の shape 名で照合する。判別子が一致した型だけに復号する。同じ 400 を複数のエラーで使える。判別子が欠落、不明、曖昧な場合はステータスだけから推測せず ClientError。
- `pub error ClientError(message: String)` を各 SDK の型モジュールに 1 回生成する。契約のみでも各操作の `fails` に含める。モデルのエラーを ID 順に列挙し、ClientError を最後に置く。成功時は `resume(output)`、Unit は `resume(())`、失敗時は `fail` を使う。
- 入力不正、通信、復号、未知の HTTP エラーはそれぞれ `input`、`transport`、`decode`、`http` を理由としてメッセージに含める。例は `GetUser: http 503`。操作名と取得できたステータスを含め、URL、認証情報、本文、入力値は含めない。自動再試行はしない。
- ストリーミング、イベントストリーム、ホスト書き換え、未対応のメソッド・バインディング・必須の通信変換は、操作 ID と原因を付けて生成前に診断する。ドキュメントや例など通信に影響しない trait は無視できる。

## HTTP テスト

[client_test.emel](examples/users/client_test.emel) は Std.Http 版の見本。汎用ライブラリの API 確定後にテスト用 handler と本文の比較を移植する。[実行手順](verification.md#生成結果の確認) に従う。外部の API や認証情報は使わない。
