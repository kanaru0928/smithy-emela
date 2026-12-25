# smithy-emela コード生成の設計

Smithy のサービス契約を Emela の `effect` として公開する。アプリケーションは同じ操作を呼び出し、本番では HTTP 通信を行う handler、テストでは型付きの値やエラーを返す handler を選ぶ。これにより、業務ロジックのテストに HTTP レスポンスや JSON を用意する必要がなくなる。

対象は Smithy Build 1.75.1 と Emela 0.29.2。現状のプラグインは検出と実行のみ対応しており、以下は生成予定のコードと利用例を示す。

## 生成するモジュール

`example.users#UserService` を例に、Emela プロジェクトの `src/` から見た配置を示す。

| パス | モジュール | 内容 |
| --- | --- | --- |
| `types.emel` | `Types` | 全 namespace のデータ型、入出力型、エラー型 |
| `example/users/user_service.emel` | `Example.Users.UserService` | サービスの effect と各操作の宣言。通信仕様が決まっている場合は HTTP クライアントと設定型もここに置く |

サービスは namespace の階層を維持する。型は namespace をまたいで相互参照できるため、エラーを含めて `Types` に集約し、型同士の循環 import を避ける。`Types` はサービスや HTTP 実装を import しない。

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
| サービス契約（effect） | `{Name}` | `Weather` | `UserService` |
| HTTP クライアント（handler） | `{Name}Client` | `WeatherClient` | `UserServiceClient` |
| サービス固有の設定型 | `{Name}ClientConfig` | `WeatherClientConfig` | `UserServiceClientConfig` |
| テスト用 handler | `Mock{Name}` | `MockWeather` | `MockUserService` |

異なる namespace に同名のサービスがある場合は、この規則だけでは名前の衝突を解消できない。両方を同時に利用する場合の命名方法は未定。

テスト用 handler は利用者が実装する例でもこの規則に従う。自動生成するかどうかは未定。

## 利用例

次のモデルはサービス契約だけを定義する。HTTP メソッドやパス、プロトコルは含まない。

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

`types.emel` では、省略可能な `email` を `Option[String]` にする。例では通信やデコードの失敗を表すために、モデル外の `ClientError` を追加する案を使う。

```emel
pub type User(id: String, name: String, email: Option[String])
pub type GetUserInput(id: String)
pub type GetUserOutput(user: User)

pub error UserNotFound(message: String)
pub error ClientError(message: String)
```

`example/users/user_service.emel` は、呼び出し側が必要とする操作とエラーを公開する。

```emel
import Types.{GetUserInput, GetUserOutput, UserNotFound, ClientError}

pub effect UserService {
  suspend fn get_user(input: GetUserInput) -> GetUserOutput
    fails UserNotFound | ClientError
}
```

### アプリケーションからの呼び出し

```emel
import Example.Users.UserService.{UserService}
import Types.{GetUserInput, UserNotFound, ClientError}

pub fn get_user_name(id: String) -> String
  fails UserNotFound | ClientError
  uses { UserService } {
  users <- UserService
  output = users.get_user(GetUserInput(id: id))
  output.user.name
}
```

### 本番とテストでの切り替え

本番では、通信仕様に基づく `UserServiceClient` がリクエストの構築、送受信、デコード、エラー変換を担う。以下は handler の選択を示す抜粋で、import、接続設定、呼び出し元のエラー処理は省略している。

```emel
with SystemHttp {
  with UserServiceClient {
    get_user_name("123")
  }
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

HTTP 実装自体のテストでは `UserServiceClient` を使い、標準ライブラリの `TestHttp` で送信内容とレスポンスの変換を検証する。

## 生成処理と中間表現（IR）

`EmelaPlugin` は `PluginContext` からモデルと設定を読み、次の流れで生成したファイルを `FileManifest` に書き出す。

```scala
val unit = SmithyToIR(model, settings)
val resolved = CollisionAvoidance(unit)
val files = Renderer(resolved)
```

[smithy4s の生成処理](https://github.com/disneystreaming/smithy4s/blob/1c7686863d457ff131c5505d2a0cfc75a1f7645b/CONTRIBUTING.md#L55-L92) を参考に、Scala 3 の `case class` と `enum` で独自の IR を定義する。全 namespace の型を `Types` に集約するため、1 回の生成対象全体を 1 つの `CompilationUnit` にまとめる。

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

## 実装前に決めること

- **型と名前** — 独自定義の単純型をラップするか、数値や日時をどの型にするか、予約語と同名の型・列挙子をどう扱うか。複数サービスの `rename` が異なる場合も、共有する `Types` 内では一意の名前が必要になる。
- **省略可能性** — `@required`、`@default`、`@clientOptional`、`@sparse` を考慮した型とデコード規則を決める。
- **HTTP とエラー** — 対応プロトコル、接続先と認証設定の渡し方、通信やデコードの失敗を `ClientError` として公開するかを決める。

## 参照先

- Smithy の [サービスと操作](https://smithy.io/2.0/spec/service-types.html)、[集約型と再帰](https://smithy.io/2.0/spec/aggregate-types.html#recursive-shape-definitions)
- Emela 0.29.2 の [モジュール](https://github.com/emela-lang/emela/blob/aa404b0/spec/language/04-modules.md)、[データ型](https://github.com/emela-lang/emela/blob/aa404b0/spec/language/05-data.md)、[エラー](https://github.com/emela-lang/emela/blob/aa404b0/spec/language/07-errors.md)、[effect と handler](https://github.com/emela-lang/emela/blob/aa404b0/spec/language/08-effects.md)
