# aws-emela-runtime 実装仕様

この文書は、別リポジトリで開発する Emela パッケージの実装者向け仕様である。
ここでは通常の生成で使う API を扱う。
`"awsSdk": true` で必要な拡張は [AWS SDK の検証手順](aws-generation.md#生成した-sdk-を-emela-で検証する)を参照。
まだ配布していないため、生成 SDK の依存に架空のバージョンを書かない。
公開後は署名が必要な SDK だけが直接依存に追加する。

## 責務と依存方向

Emela 0.29.2 を対象とし、公開モジュール名を `AwsRuntime` にする。
[smithy-emela-runtime v0.1.0 の接続契約](https://github.com/kanaru0928/smithy-emela-runtime/blob/v0.1.0/docs/integration.md) と [設定のライフサイクル](https://github.com/kanaru0928/smithy-emela-runtime/blob/v0.1.0/docs/runtime.md) に合わせる。

| 所有者 | 責務 |
| --- | --- |
| 生成 SDK | 操作の選択、モデル型、プロトコル変換、認証方式の選択、設定の生成、送受信、エラーの変換 |
| `SmithyEmelaRuntime` | `Auth.Provider[T]` と `ConfigError`、共通の `ClientError`、通信値の変換 |
| `AwsRuntime` | AWS 認証情報の取得と有効期限、サービス別の接続先と署名範囲の解決、SigV4 署名 |
| `Client.Http` | 決定済みリクエストの送信とバイト列の受信。認証情報取得用の通信にも利用できる |

コアから AWS への依存や、AWS から生成されたサービス型への依存を作らない。
直接 import する Pome を `Pome.toml` に宣言する。
コアは `github.com/kanaru0928/smithy-emela-runtime` v0.1.0、通信は `github.com/kanaru0928/http-client-emela` v0.1.0 を基準にする。
Node.js 実装の外部関数を使う場合はその Pome のみを明示的に許可する。

## 公開 API

次はシグネチャを示す。
非公開フィールド名は変更できる。
テストと固定値の利用向けに、検証済みの Credentials を作る公開関数も用意する。

```emel
import SmithyEmelaRuntime.Auth.{Provider, ConfigError}
import Std.Bytes.{Bytes}
import Std.Instant.{Instant}

pub opaque type Credentials(
  access_key: String, secret_key: String,
  token: Option[String], expires: Option[Instant],
)
pub error EndpointFailure
pub error SigningFailure
pub type Resolved(
  url: String, headers: List[(String, String)],
  region: String, signing_name: String,
)

pub fn credentials(
  access_key: String, secret_key: String,
  token: Option[String], expires: Option[Instant],
) -> Credentials fails ConfigError
pub fn default_provider() -> Provider[Credentials]
pub fn expires_at(value: Credentials) -> Option[Instant]
pub fn resolve(
  service_id: String, region: String, parameters: List[(String, String)],
) -> Resolved fails EndpointFailure
pub fn sign(
  credentials: Credentials, endpoint: Resolved, now: Instant,
  method: String, url: String, headers: List[(String, String)], body: Bytes,
) -> List[(String, String)] fails SigningFailure
```

`Credentials` は秘密値を公開するアクセサーや `Show` を持たせない。
例外、診断、ログにはキー、トークン、署名、本文、取得先の応答、署名対象の URL を含めない。
実際の署名計算は実績のある暗号ライブラリの SHA-256 と HMAC-SHA256 を使う。
外部関数や新規依存を選ぶ際は、対応ターゲット、公開版、ライセンス、テスト方法を先に確認する。

## 認証情報の解決

`default_provider()` の呼び出し時点では入出力を行わない。
生成 SDK が設定を構築するときに `Auth.resolve(provider)` を 1 回呼ぶ。
コアの取得関数の型は `fn() -> T fails ConfigError uses { ProcessHost, Async }` である。
ファイル、環境、時計、HTTP は内部で差し替えられるようにして、公開する Provider の effect を増やさない。

| 順位 | 取得元 | 入力と検査 |
| --- | --- | --- |
| 1 | 環境変数 | `AWS_ACCESS_KEY_ID` と `AWS_SECRET_ACCESS_KEY` の組。必要に応じて `AWS_SESSION_TOKEN` を読む |
| 2 | 共有プロファイル | `AWS_PROFILE` または default を選ぶ。`AWS_SHARED_CREDENTIALS_FILE` と `AWS_CONFIG_FILE` の指定を尊重し、同一プロファイルの静的なキーとトークンを読む |
| 3 | ECS | [コンテナ認証情報の設定](https://docs.aws.amazon.com/sdkref/latest/guide/feature-container-credentials.html)に従って相対 URI を優先する。接続先を検証し、必要な認可トークンを取得先以外に渡さない |
| 4 | EC2 | [IMDS の設定](https://docs.aws.amazon.com/sdkref/latest/guide/feature-imds-credentials.html)で無効化された場合は通信しない。IMDSv2 のトークンを取得し、ロール名と認証情報を順に読む |

この探索順は本パッケージの契約である。
取得元が未設定のときだけ次へ進む。
キーの片方だけ、空文字、明示した設定の欠落、未対応プロファイル、取得失敗、期限切れ、不正な時刻は `ConfigError` にする。
どこにも設定がない場合も同じエラーにする。
取得先の通信は時間と応答サイズに上限を設け、リダイレクトを追わない。
メタデータ用トークンとサービスに送るセッショントークンを区別する。

取得時に判明した期限を `expires_at` が返す。
利用中の設定を変更せず、更新はアプリが新しい設定を作って切り替える。
操作中に Provider を再実行しない。
`now >= expires` なら新たな送信を拒否する。
期限不明の場合は `None` とし、架空の有効期限を設定しない。

## 操作ごとの処理

1. 生成 SDK はサービスの完全な shape ID、リージョン、モデルのルールで必要なパラメーターを `resolve` に渡す。
   キーはルール上の名前、文字列は元の値、真偽値は `true` または `false` とし、未指定値を省く。
2. `resolve` は対象モデルのエンドポイントルールに従い、URL、追加ヘッダー、署名リージョン、署名サービス名を返す。
   ルールとパーティションの出典・版を固定し、サービス名からホストや署名名を推測しない。
   例えば Lambda の署名サービス名は `lambda` である。
   S3 ではバケットの配置やパスの扱いを対象ルールで検証する。
3. 生成 SDK は追加ヘッダーを統合し、エンコード済みのパス、クエリ、本文のバイト列を確定する。
   署名直前の時刻を取得して `sign` を呼び出す。
4. `sign` は [AWS の署名仕様](https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_sigv-create-signed-request.html)に従って SigV4 の認証ヘッダーを作り、送信するヘッダー全体を返す。
   一時認証情報はセッショントークンも適用する。
   Host、日時、既存の認証ヘッダー、重複するヘッダー、非標準ポート、既存のパーセント符号化を検査する。
   署名方式や署名対象を保証できない場合は失敗させる。
5. 生成 SDK は署名対象と同じメソッド、URL、ヘッダー、本文で一度だけ送信する。
   署名後に再エンコード、本文変換、リダイレクト、自動再試行を行わない。
   通信実装が署名に必要な値を変更する場合、その組み合わせをサポート対象に含めない。

| 失敗 | 呼び出し元での扱い | 署名回数 | サービス送信回数 |
| --- | --- | ---: | ---: |
| 設定作成時の認証情報取得・検証 | `ConfigError` | 0 | 0 |
| エンドポイント解決・入力変換 | `ClientError(operation:, kind: Input)` | 0 | 0 |
| 送信直前に期限切れ | `Auth` | 0 | 0 |
| 署名失敗 | `Auth` | 1 | 0 |
| サービスへの通信失敗 | `Transport` | 1 | 1 |
| HTTP 応答取得後 | プロトコルに従って成功、モデルエラー、`Decode`、`UnknownServiceError` に変換 | 1 | 1 |

## 受け入れテスト

実 AWS アカウント、開発端末のプロファイル、実際のメタデータサービスに依存しない。
Emela の `check` と `test` をパッケージ単体と別 Pome の利用例で実行する。

- 取得元を 4 種類とも偽物に差し替え、各取得元の単独成功、優先順位、全未設定、不完全な値、失敗時の打ち切り、無効化時の通信 0 回を検証する。
- 1 設定で 2 操作を実行し、取得 1 回、署名 2 回、送信 2 回を確認する。
  期限直前と期限ちょうど、再生成の成功と失敗、旧設定への影響も固定時計で検証する。
- 公式の固定例に基づく署名の値を比較する。
  別に記録用の署名関数と HTTP handler を使い、両者に渡った URL、クエリの重複、ヘッダー、非 UTF-8 本文の一致を検証する。
- [固定された AWS モデル](https://github.com/aws/aws-sdk-go-v2/tree/f2a16bcdd62fa0e69a1c2a386c68e54150b63c9d/codegen/sdk-codegen/aws-models) から対象操作を `operations` で選ぶ。
  Lambda GetFunction、S3 ListObjectsV2、DynamoDB GetItem、Secrets Manager GetSecretValue、STS GetCallerIdentity、EC2 DescribeInstances、CloudWatch ListMetrics で成功、既知・未知のエラー、不正な本文を確認する。
- ストリーム、イベントストリーム、未対応の署名方式・エンドポイント機能は操作 ID と原因を診断する。
  未署名での代替送信を禁止する。
  認証不要の自作 API は AWS パッケージなしでコンパイルし、署名・認証情報取得とも 0 回にする。
