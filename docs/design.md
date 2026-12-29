# smithy-emela コード生成の設計

Smithy のサービス契約を Emela の `effect` として公開する。アプリケーションは同じ操作を呼び出し、本番では HTTP 通信を行う handler、テストでは型付きの値やエラーを返す handler を選ぶ。これにより、業務ロジックのテストに HTTP レスポンスや JSON を用意する必要がなくなる。

完成条件は、通信仕様を含む Smithy モデルから Emela アプリケーションが呼び出せる HTTP クライアントを生成できること。生成した型・effect・handler を使い、リクエスト送信、応答の復号、エラー変換まで検証する。サーバーとモックの自動生成は対象外とする。

対象は Smithy Build 1.75.1 と Emela 0.29.2。
現在のプラグインは型とサービス契約の生成に対応している。
HTTP クライアントは [7 プロトコル](generation.md#生成対象と設定) に対応している。

| 実装時に確認すること | 参照先 |
| --- | --- |
| モデルの選択、IR、型変換、命名、診断 | [生成規則](generation.md) |
| 接続先、HTTP バインディング、エラー処理 | [HTTP クライアント仕様](http.md) |
| 入出力の見本、実行手順、合格条件 | [検証仕様](verification.md) |

独自の単純型は[専用の型で包む](generation.md#独自の単純型)。接続先は[サービス固有の設定型で渡す](http.md#接続先の渡し方)。生成物は[設定と出力の対応](generation.md#生成対象と設定)で決まる。

## 配布と依存関係

ジェネレーター、コア、AWS ランタイム、汎用 HTTP ライブラリは独立した 4 リポジトリで管理し、それぞれバージョンを付けて配布する。

| リポジトリ | 配布物 | 責務 |
| --- | --- | --- |
| `smithy-emela` | 汎用プラグインと AWS 拡張（各 1 JAR） | Scala のジェネレーター、生成仕様、検証用モデルとテスト |
| `smithy-emela-runtime` | コア（Pome） | プロトコルの共通処理、認証情報を取得する Provider の契約。HTTP の送受信は汎用ライブラリに委譲する |
| `aws-emela-runtime` | AWS ランタイム（Pome） | AWS の認証情報の自動探索、エンドポイント解決、リクエスト署名。コアに依存する |
| `http-client-emela` | 独立した Pome | HTTP のリクエストと応答、バイト列の送受信、実行環境ごとの通信実装。Smithy と AWS には依存しない |

`core` は Smithy Build プラグイン `emela` の登録、モデルの走査、IR、命名、HTTP クライアントの共通処理を持つ。
REST JSON と RPC v2 CBOR は `core` 単独で生成できる。
`aws` は `core` が定義する `ClientExtensionProvider` を実装し、SigV4、サービス別の接続先パラメーター、AWS JSON、REST XML、AWS Query、EC2 Query の生成処理を追加する。
生成時に `ServiceLoader` で拡張を検出するため、`core` から `aws` へのビルド依存はない。

サービス固有の型、操作、設定、ランタイムを呼び出すコードはプラグインが生成し、利用側のプロジェクトでコンパイルする。
生成した SDK の実行時に Scala やプラグインの JAR は不要。

コアから AWS ランタイムへの依存は持たせない。自作 API が restJson1 を使うだけで AWS の認証情報探索や署名を要求しない。生成コードが直接 import する Pome は、利用者のプロジェクトで直接依存に指定する。[Pome の依存規則](https://github.com/emela-lang/emela/blob/aa404b0/spec/language/04-modules.md) に従う。

### 共通エラー

契約だけを生成する場合も、各 SDK は [コアの共通型](https://github.com/kanaru0928/smithy-emela-runtime/blob/v0.1.0/src/lib.emel) を import する。
コアは特定のサービスや AWS、汎用 HTTP ライブラリの型に依存しない。
生成コードはコアの値ごとの変換関数を使い、リクエストの組み立てと応答の分解を行う。

```emel
pub enum ClientErrorKind {
  Input
  Auth
  Transport
  Decode(status: Int)
  UnknownServiceError(status: Int, code: Option[String])
}

pub error ClientError(operation: String, kind: ClientErrorKind)
```

`operation` は Smithy の元の操作名（例は `GetUser`）とする。
呼び出し側は `escape` でモデルエラーと `ClientError` を区別し、後者は `kind` をパターンマッチして処理する。
[分類と保持する情報](http.md#応答と失敗)は各 SDK で共通とする。

### 認証

認証情報の取得にはコアの `Auth.Provider[T]` を使う。
AWS の認証情報型は `aws-emela-runtime` が定義する。
操作名が決まる前の `make_config` で取得に失敗すると `Auth.ConfigError` が返る。
操作中の認証情報の適用や署名に失敗すると、その操作名を持つ `ClientError` の `Auth` が返る。

HTTP Bearer 認証付きのサービスでは、生成モジュールの `make_config` に接続先と `Auth.Provider[String]` を渡す。
設定生成時にトークンを一度取得し、空文字や改行は `Auth.ConfigError` とする。
例えば `Catalog` の場合は次のように設定する。

```emel
import Catalog
import SmithyEmelaRuntime.Auth

pub fn configure(endpoint: String) {
  Catalog.make_config(endpoint, Auth.environment("CATALOG_TOKEN"))
}
```

操作実行時は設定を再利用し、`@auth([])` を指定した操作には認証ヘッダーを付けない。
全操作が認証不要なら従来どおり接続先だけで設定を構築できる。
AWS の認証情報取得と署名は [別パッケージの仕様](aws-emela-runtime.md) にまとめた。

### AWS SigV4

この節は `awsSdk` を省略するか `false` にした場合を扱う。
`true` の場合は [AWS SDK 向けの設定](generation.md#aws-sdk-向けの設定)を参照。

[固定モデル](aws-emela-runtime.md#受け入れテスト) から `operations` で対象を選択する。
Lambda GetFunction、S3 ListObjectsV2、DynamoDB GetItem、Secrets Manager GetSecretValue、STS GetCallerIdentity、EC2 DescribeInstances、CloudWatch ListMetrics のみ対応する。
DynamoDB は有効な `module`（例 `dynamo_db`）、CloudWatch は `protocol`（検証時は `smithy.protocols#rpcv2Cbor`）を明示する。
S3 の構造体は `RestoreStatus`、列挙子は `OptionalObjectAttributesRestoreStatus` として生成する。
HTTP ヘッダーには元の値 `RestoreStatus` を送る。
DynamoDB はテーブル名を使用し、アカウント別の接続先解決が必要になる ARN は拒否する。
STS はリージョン別の SigV4 を選択する。
SigV4a 単独の操作や異なる認証方式の混在は生成時に診断する。

署名する SDK では [ランタイムの利用例](https://github.com/kanaru0928/aws-emela-runtime/tree/410fe69fdaad049936c406bbd0d1fd8dd1e4d234/examples/consumer) と同様に、ローカルの `aws-emela-runtime` と `sigv4` を Pome の `[replace]` で指定する。
`make_config(region, AwsRuntime.default_provider())` で認証情報を一度取得し、生成クライアントの外側で `Client.Http` と `Std.Clock.Clock` のハンドラーを開く。
各操作は接続先と本文を確定し、送信直前に期限を確認して署名する。
期限切れや署名失敗の場合は `ClientError` の `Auth` を返し、送信しない。

## 生成するモジュール

`example.users#UserService` を例に、Emela プロジェクトの `src/` から見た配置を示す。

| パス | モジュール | 内容 |
| --- | --- | --- |
| `user_service_types.emel` | `UserServiceTypes` | 選択したサービスから参照するデータ型、入出力型、エラー型 |
| `user_service.emel` | `UserService` | サービスの effect と各操作の宣言。通信仕様が決まっている場合は HTTP クライアントと設定型もここに置く |

1 回の生成で 1 サービスを選ぶ。namespace をまたいで参照する型も、エラーを含めてサービス専用の型モジュールに集約する。依存方向は `UserService` → `UserServiceTypes` に限定し、循環 import を防ぐ。[別の SDK と同名の型を使う例](generation.md#同じ名前の型を区別する方法)も参照。

| Smithy | Emela |
| --- | --- |
| `service` | サービスごとのモジュールに `pub effect` を定義 |
| `operation` | effect 内の `suspend fn`。入力を引数、出力を戻り値にする |
| `structure` | `pub type` |
| `union`、`enum`、`intEnum` | `pub enum`。元の列挙値は通信時の変換に使う |
| `@error` 付きの structure | `pub error` |
| サービス共通のエラーと操作固有のエラー | 重複を除いて各操作の `fails` に含める |
| 省略可能なメンバー | `Option[A]` |

## サービスとクライアントの命名

Smithy のサービス名を `{Name}` とし、末尾の `Service` は追加も削除もしない。Emela 0.29.2 では import に別名を付けられないため、クライアントと設定型にもサービス名を含める。
| 役割 | 命名規則 | `Weather` の場合 | `UserService` の場合 |
| --- | --- | --- | --- |
| 型モジュール | `{Name}Types` | `WeatherTypes` | `UserServiceTypes` |
| サービス契約（effect） | `{Name}` | `Weather` | `UserService` |
| HTTP クライアント（handler） | `{Name}Client` | `WeatherClient` | `UserServiceClient` |
| サービス固有の設定型 | `{Name}ClientConfig` | `WeatherClientConfig` | `UserServiceClientConfig` |
| テスト用 handler | `Mock{Name}` | `MockWeather` | `MockUserService` |

同名サービスも完全な shape ID で選択できる。出力は SDK ごとに独立させる。1 つのアプリに同名サービスを組み込む場合は[出力モジュールの指定](generation.md#出力モジュールの指定)で区別する。

テスト用 handler は利用者が実装する例でもこの規則に従う。

## 利用例

次のモデルは[実行例の入力](examples/users/users.smithy)で、サービス契約だけを定義する。HTTP メソッドやパス、プロトコルは含まない。

```smithy
$version: "2"

namespace example.users

service UserService {
    version: "2026-01-01"
    operations: [GetUser]
}

operation GetUser {
    input: GetUserInput
    output: GetUserOutput
    errors: [UserNotFound]
}

structure GetUserInput {
    @required
    id: String
}

structure GetUserOutput {
    @required
    user: User
}

structure User {
    @required
    id: String
    @required
    name: String
    email: String
}

@error("client")
structure UserNotFound {
    @required
    message: String
}
```

### 生成する型とサービス契約

`user_service_types.emel` では、省略可能な `email` を `Option[String]` にする。例では通信やデコードの失敗を表すために、`SmithyEmelaRuntime` の共通エラー `ClientError` を使う。

```emel
pub type User(id: String, name: String, email: Option[String])
pub type GetUserInput(id: String)
pub type GetUserOutput(user: User)

pub error UserNotFound(message: String)
```

`user_service.emel` は、呼び出し側が必要とする操作とエラーを公開する。

```emel
import SmithyEmelaRuntime.{ClientError}
import UserServiceTypes.{GetUserInput, GetUserOutput, UserNotFound}

pub effect UserService {
  suspend fn get_user(input: GetUserInput) -> GetUserOutput
    fails UserNotFound | ClientError
}
```

### アプリケーションからの呼び出し

```emel
import UserService.{UserService}
import SmithyEmelaRuntime.{ClientError}
import UserServiceTypes.{GetUserInput, UserNotFound}

pub fn get_user_name(id: String) -> String
  fails UserNotFound | ClientError
  uses { UserService } {
  users <- UserService
  output = users.get_user(GetUserInput(id: id))
  output.user.name
}
```

### 本番とテストでの切り替え

本番では、通信仕様に基づく `UserServiceClient` がリクエストの構築、送受信、デコード、エラー変換を担う。
以下では `Client.Node` の `SystemHttp` を使う。

```emel
config = UserServiceClientConfig(endpoint: "https://example.test/api")
with SystemHttp(max_request: 0, max_response: 1048576), UserServiceClient(config: config) {
  get_user_name("123")
}
```

アプリケーションのテストでは、利用者が用意した handler で同じ関数を呼ぶ。成功時は入力の ID を使ってユーザーを返し、失敗時は `UserNotFound` を発生させる。

```emel
pub handler MockUserService: UserService {
  suspend fn get_user(input, resume) {
    resume(GetUserOutput(
      user: User(id: input.id, name: "Kanaru", email: None),
    ))
  }
}

pub handler MockUserServiceNotFound: UserService {
  suspend fn get_user(input, resume) {
    fail UserNotFound(message: "User not found")
  }
}
```

```emel
with MockUserService {
  get_user_name("123")
}
```

```emel
with MockUserServiceNotFound {
  get_user_name("123")
}
```

HTTP 実装自体のテストでは `UserServiceClient` を使い、汎用 HTTP ライブラリのテスト用 handler で送信内容とレスポンスの変換を検証する。

## 生成処理と中間表現（IR）

`EmelaPlugin` は `PluginContext` からモデルと設定を読み、次の流れで生成したファイルを `FileManifest` に書き出す。

```scala
val unit = SmithyToIR(model, settings)
val resolved = CollisionAvoidance(unit)
val files = Renderer(resolved)
```

[smithy4s の生成処理](https://github.com/disneystreaming/smithy4s/blob/1c7686863d457ff131c5505d2a0cfc75a1f7645b/CONTRIBUTING.md#L55-L92) を参考に、Scala 3 の `case class` と `enum` で独自の IR を定義する。選択したサービスと参照先の型を 1 つの `CompilationUnit` にまとめる。

| 処理 | 責務 |
| --- | --- |
| `SmithyToIR` | Smithy 標準のモデル解析機能を使い、Emela の型、フィールドの省略可否、操作の入出力とエラー、識別子の候補を決める。 |
| `CollisionAvoidance` | 出力先のモジュールごとに宣言名の衝突を調べ、解決後の `CompilationUnit` を返す。クライアントや設定型の名前も対象にする。 |
| `Renderer` | 解決済みの IR から出力パスと Emela のソースコードを直接組み立てる。ファイル、import、宣言の順序を明示して出力を再現可能にする。 |

IR では型参照に Smithy の shape ID を使い、出力名が変わっても参照先を維持する。元のメンバー名や列挙値も保持する。例えば `displayName` を Emela の `display_name` に変換しても、通信時の名前を決める際に元の名前を参照できる。

IR の変換は通常の Scala 関数として実装する。汎用的な Emela の構文木や独自のプラグイン機構は導入しない。

## 検証

- MUnit で IR への変換と名前の衝突解決を個別に検証する。同名の型を含むモデルでは、名前の解決後も各フィールドが元の型を参照することを確認する。
- MUnit でプラグインの検出を引き続き確認し、最小モデルと `MockManifest` を使って出力パスと内容を検証する。namespace 間の相互参照、同名の型、エラーの重複も対象にする。
- `sbt test` を実行し、生成した全モジュールを import する Emela プロジェクトで `emela check` を通す。
- `emela test` で、同じ `get_user_name` が成功時に `"Kanaru"` を返し、失敗時に `UserNotFound` を伝えることを確認する。

## 完成の判定

[HTTP 入力](examples/users/http.smithy) と [設定](examples/users/smithy-build.json) から生成した 2 ファイルを、必要な Pome に依存する利用者のプロジェクトに加え、[受け入れテスト](verification.md) で送信内容、成功値、モデル上のエラー、通信・復号失敗を検証する。手書きのクライアントやモックへの置き換えでこの判定を代用しない。

## 参照先

- Smithy の [サービスと操作](https://smithy.io/2.0/spec/service-types.html)、[集約型と再帰](https://smithy.io/2.0/spec/aggregate-types.html#recursive-shape-definitions)
- Emela 0.29.2 の [モジュール](https://github.com/emela-lang/emela/blob/aa404b0/spec/language/04-modules.md)、[データ型](https://github.com/emela-lang/emela/blob/aa404b0/spec/language/05-data.md)、[エラー](https://github.com/emela-lang/emela/blob/aa404b0/spec/language/07-errors.md)、[effect と handler](https://github.com/emela-lang/emela/blob/aa404b0/spec/language/08-effects.md)
