# モデルから Emela ソースへの変換

[設計の概要](design.md) の `GetUser` を基準に、生成処理の入出力とテストで観測する振る舞いを定義する。
クライアント生成のうち、現在は [7 プロトコル](generation.md#生成対象と設定) に対応する。

## プラグインの境界

公開名は `emela`。Smithy Build が検証したモデルを [PluginContext](https://github.com/smithy-lang/smithy/blob/1.75.1/smithy-build/src/main/java/software/amazon/smithy/build/PluginContext.java) の `getModel()`、プラグイン設定を `getSettings()` から取得する。入力ファイルを独自に再解析しない。

設定例と選択規則は[生成対象と設定](#生成対象と設定)を参照。出力は `getFileManifest()` が返す [FileManifest](https://github.com/smithy-lang/smithy/blob/1.75.1/smithy-build/src/main/java/software/amazon/smithy/build/FileManifest.java) の `writeFile` に相対パスと本文を渡す。通常の出力先は Emela プロジェクトの `src/` に対応する。
`pomeService` を指定した場合だけ、出力先を Pome のルートとして扱い、`Pome.toml` を生成する。
`main.emel` とテスト用 handler はどちらの場合も出力しない。

## 生成対象と設定

1 回の生成対象は `service` に指定した完全な shape ID のサービス 1 件。以下はプロトコル宣言のない [users.smithy](examples/users/users.smithy) に対する契約生成例。

```json
{
  "version": "1.0",
  "plugins": {
    "emela": { "service": "example.users#UserService" }
  }
}
```

設定は JSON オブジェクト。
以下のキーだけを受け付け、`operations` と `awsSdk` 以外の値には空でない文字列を指定する。

| キー | 省略時 | 指定時 |
| --- | --- | --- |
| `service` | 診断。空モデルと空設定の組み合わせだけは既存の検出テスト用に出力 0 件で成功 | namespace を含む service ID。未定義・別の shape 種別・不正な ID は診断 |
| `protocol` | サービスが宣言したプロトコルから選ぶ | 下記の 7 種類からプロトコルの shape ID を指定する。モデルにプロトコル宣言があれば、その中に指定値が必要 |
| `operations` | resource 経由を含む全操作 | サービス内の完全な操作 ID の配列。空配列や重複は不可。例は `["example.users#GetUser"]` |
| `module` | サービス名からファイル名を生成 | 出力ファイルの共通部分だけを指定。下記の規則に従う |
| `awsSdk` | `false` | 真偽値。`true` では [AWS SDK 向けの設定](#aws-sdk-向けの設定)を適用する |
| `pomeService` | Emela ソース 2 ファイルのみ | `awsSdk: true` のときに AWS モデルのファイル名から `.json` を除いた名前を指定し、[サービス別 Pome](#サービス別-pome) を生成する |

既定の設定では、次の規則でプロトコルを選ぶ。

| モデルと設定 | 結果 |
| --- | --- |
| 宣言なし、protocol 指定なし | 型と effect のみ。HTTP trait だけから通信形式を推測しない |
| 対応プロトコルを 1 件だけ宣言、または宣言なしで対応プロトコルを明示 | 型、effect、設定型、HTTP handler を生成。選択した操作だけを検査し、操作 ID 順に生成 |
| 複数宣言 | protocol 指定を必須とし、宣言済みの対応プロトコル を選択したときだけクライアントを生成 |
| 未対応プロトコルのみ、未知の指定、宣言との不一致 | service ID と対象プロトコルを示して停止。契約だけの生成に切り替えない |

生成できるプロトコルは `aws.protocols#restJson1`、`aws.protocols#restXml`、`aws.protocols#awsJson1_0`、`aws.protocols#awsJson1_1`、`aws.protocols#awsQuery`、`aws.protocols#ec2Query`、`smithy.protocols#rpcv2Cbor`。REST の URI とメソッドの規則を RPC に適用しない。

プロトコル宣言は組み立て済みモデル上の protocolDefinition trait を持つ trait から取得する。モデルで参照される外部 trait の定義は Smithy Build 側で解決しておく。明示指定はプロトコル宣言のない既存モデルに通信形式を指定する手段で、モデル自体を書き換えない。

### AWS SDK 向けの設定

AWS のモデルと trait 定義を読み込んだ上で、`plugins.emela` に次のように指定する。

```json
{
  "service": "com.amazonaws.s3#AmazonS3",
  "module": "sdk",
  "awsSdk": true
}
```

`protocol` を省略すると、宣言された対応プロトコルを完全な shape ID の昇順に並べて先頭を選ぶ。
選択できないときは診断を返す。
`protocol` を指定した場合の検証と `operations` で対象を絞り込む方法は通常の生成と同じ。

通常の生成で SigV4 の対象を [7 操作](design.md#aws-sigv4) に限定する制約を外し、操作ごとに認証方式を選ぶ。
生成したクライアントは `aws-emela-runtime` の未公開の拡張を必要とする。
ストリーミングの blob は全体をバッファに保持する。
EventStream を使う操作は `effect` に含めるが、HTTP handler はリクエストを送信せずに `ClientError` の `Input` を返す。
対象モデルの版と操作数は[一括生成の手順](aws-generation.md)を参照。

### サービス別 Pome

上記の設定に `"pomeService": "s3"` を追加すると、`Pome.toml`、`src/lib.emel`、`src/types.emel` を出力する。
この場合も `module` の検証は行うが、ファイル名と型モジュール名 `Types` は固定する。
型への参照を描画するときに `Types` を使い、通信上の文字列は変更しない。

`pomeService` は 2 文字以上で `[a-z0-9]+(-[a-z0-9]+)*` に一致する名前とする。
パッケージ名は `github.com/kanaru0928/aws-sdk-emela/<pomeService>`、ルートモジュール名は `Aws` とハイフン区切りの各語の先頭を大文字にした名前を連結する。
既存の公開名に合わせて、`dynamodb` は `AwsDynamoDb`、`cloudwatch` は `AwsCloudWatch` とする。
XML と Query の場合は `xml-emela`、RPC v2 CBOR の場合は `cbor-emela` を直接依存に追加する。
生成先の親ディレクトリにある `target/aws-emela-runtime` をランタイムと署名用 Pome の参照元にする。

## 出力モジュールの指定

生成単位は常に 1 サービス。
`pomeService` を省略した場合はファイル名の共通部分を `base` とし、出力は `base.emel` と `base_types.emel`。既定の `base` はサービス名の snake_case。任意の `module` は小文字の snake_case（`[a-z][a-z0-9]*(_[a-z][a-z0-9]*)*`）で、ディレクトリ指定は禁止。Emela の予約モジュール名、Pome のエントリー名、無効なモジュール名も拒否する。

例として `shop#UserService` と `admin#UserService` を個別に生成する場合、後者に `"module": "admin_users"` を指定すると `admin_users.emel` と `admin_users_types.emel` になる。公開する shape 名、effect 名、HTTP の値は変えない。生成したサービスファイル内の import も変更後の型モジュールを参照する。

```emel
import UserService
import AdminUsers
import UserServiceTypes
import AdminUsersTypes

pub type PairOfUsers(shop: UserServiceTypes.User, admin: AdminUsersTypes.User)

pub fn configs() -> (UserService.UserServiceClientConfig, AdminUsers.UserServiceClientConfig) {
  (UserService.UserServiceClientConfig(endpoint: "https://shop.test"),
   AdminUsers.UserServiceClientConfig(endpoint: "https://admin.test"))
}
```

各 SDK は別の manifest に出力する。別の実行の出力は検査できないため、統合時に両方のファイル名と復元したモジュール名を照合し、重複があれば上書きせず module を指定し直す。この規則は `Foo` の型モジュールと `FooTypes` のサービスモジュールにも適用する。

## 操作の収集

サービスの操作は [TopDownIndex.getContainedOperations](https://github.com/smithy-lang/smithy/blob/1.75.1/smithy-model/src/main/java/software/amazon/smithy/model/knowledge/TopDownIndex.java) で取得し、resource 経由の操作も含める。操作の入出力と [OperationShape.getErrors(service)](https://github.com/smithy-lang/smithy/blob/1.75.1/smithy-model/src/main/java/software/amazon/smithy/model/shapes/OperationShape.java) を起点に、メンバーの参照先を shape ID で一度ずつ辿る。標準の単純型は組み込みの型に対応付ける。trait 定義、mixin 自体、resource 自体、member 単体は型として出力しない。

同じ型は各 SDK の型モジュールに一度だけ宣言する。操作がないサービスは空の effect を作れないため、サービス ID を含む診断を返す。原因は [Emela の effect 宣言規則](https://github.com/emela-lang/emela/blob/aa404b0/spec/language/08-effects.md) の E4010。

## IR が保持する情報

以下の表は Scala の型に求める情報を示す。型名やケースクラスの引数順をテストの契約にはしない。

| 要素 | 保持する情報 | 利用先 |
| --- | --- | --- |
| CompilationUnit | 対象全体の型宣言、サービス宣言、ID から出力名・モジュールへの対応 | 衝突検出、ファイル配置 |
| 型宣言 | shape ID、宣言の種類、メンバー、列挙値とその元の文字列または整数 | 型定義と変換処理 |
| 型参照 | 基本型、ID による参照、リスト要素、マップのキーと値、各位置の省略可否 | 型の描画、再帰参照の解決 |
| フィールド | member ID、元の名前、出力名、通信上の名前、型、既定値、元の位置 | コンストラクタと符号化・復号 |
| サービス | service ID、モジュール、effect 名、各操作、通信仕様がある場合のクライアントと設定型 | サービスファイル |
| 操作 | operation ID、関数名、入出力、サービスごとに統合したエラー、HTTP バインディング | effect、handler |

同じ操作を複数サービスが使っても、サービス固有のエラーを別のサービスに漏らさない。型の参照先を IR に再帰的に展開せず、ID のまま残す。生成専用の宣言は「所有するサービス ID と役割」の組で識別し、モデル内の同名 shape と混同しない。

### GetUser の追跡例

| 入力 | IR で解決すること | 出力 |
| --- | --- | --- |
| `example.users#User$email` | 参照先は String、省略可 | `email: Option[String]` |
| `example.users#GetUserOutput$user` | 参照先は `example.users#User`、必須 | `user: User` |
| `example.users#GetUser` | 入出力 ID、`UserNotFound`、操作名の変換 | `suspend fn get_user(input: GetUserInput) -> GetUserOutput` と `fails` |
| `example.users#UserService` | サービス名から 2 ファイルのパスを決定 | `user_service.emel`、`user_service_types.emel` |

### 操作のエラー

操作固有とサービス共通のモデルエラーを shape ID で重複排除し、ID の昇順に `fails` に並べる。
最後にコアから import した `ClientError` を一度だけ加える。
モデルエラーがない操作も `fails ClientError` とする。
契約だけを生成する場合も同じ規則を使う。

型モジュールにはモデルの `@error` を個別の `pub error` として出力する。
コアの `ClientError` と `ClientErrorKind` は外部参照として扱い、生成補助名の採番対象に含めない。
モデルに同名の型がある場合は既存のモジュール修飾規則で区別する。
HTTP handler は [応答と失敗](http.md#応答と失敗) の照合に元のエラー shape 名を使い、`ClientError.operation` には変換前の操作名を渡す。

## 省略可能性

[NullableIndex.isMemberNullable](https://github.com/smithy-lang/smithy/blob/1.75.1/smithy-model/src/main/java/software/amazon/smithy/model/knowledge/NullableIndex.java) に `CheckMode.CLIENT` を指定する。構造体とコレクションの各位置で一度だけ判定し、同じ位置を二重に Option で包まない。

| 入力 | クライアントの型 | 振る舞い |
| --- | --- | --- |
| 通常の構造体の `@required` | `T` | 欠落時に適用可能な既定値がなければ復号失敗 |
| 任意のメンバー | `Option[T]` | 欠落は `None`。送信時はキーを省略 |
| 非 null の有効な既定値がある通常のメンバー | `T` | 欠落時にモデルの既定値を適用 |
| `@clientOptional` または `@input` 構造体のメンバー | `Option[T]` | 必須指定があってもクライアントでは省略可能。通信に必須のラベル欠落は送信前に検出 |
| `@sparse` list の要素、map の値 | `Option[T]` | 要素位置やキーを維持したまま null を表す。map のキーは必須 |

例の `GetUserInput` には `@input` がないため `id: String` になる。名前が `Input` で終わるだけでは判定しない。`@input` を加えると `id: Option[String]` に変わる。外側のフィールドも任意なら `Option[List[Option[String]]]` のように異なる位置の Option を維持する。

## 出力と診断

- 宣言と操作は完全な shape ID、ファイルは相対パス、import はモジュール名と項目名で昇順に並べる。メンバーと列挙子はモデル内の宣言順を維持する。文字列は UTF-8、改行は LF、ファイル末尾に改行を 1 つ置く。
- 同じモジュール自身への import と重複項目を除く。標準型との衝突やパスの重複も書き込み前に検出する。型モジュールからサービスを参照しない。
- 設定、未対応の形状、名前の衝突、通信仕様の不整合は、対象の設定キーまたは shape ID、原因、修正候補を含む診断として返す。例は `example.users#GetUserInput$id: HTTP label "id" has no matching URI placeholder`。診断を対象 ID 順にまとめ、生成に失敗したモデルのファイルを部分的に書き出さない。

## 独自の単純型

Smithy の `string UserId` は専用の型に変換する。

```emel
pub type UserId(value: String)
pub type GetUserInput(id: UserId)
```

入力は `GetUserInput(id: UserId(value: "123"))` と書く。`OrderId` を誤って渡すと型検査で検出できる。通信時には中身の `"123"` を使う。見本の `users.smithy` は組み込みの `String` を直接参照するため、ラッパーを生成しない。

## 型と命名の規則

標準の単純型は直接対応付け、モデル側で定義された単純型には原則として上記の専用型を使う。
ただし、サービスの `rename` と名前変換を適用した結果が対応する組み込み型の名前と一致するときは、その型を直接使う。
例えば `string String` は `String`、`boolean Bool` は `Bool` になる。
通常の生成では `string Bool` のように対応先と異なる標準型名との衝突は診断する。

| Smithy | Emela | 変換時の注意 |
| --- | --- | --- |
| boolean / string | `Bool` / `String` | 通信上の文字列と識別子を区別する |
| byte / short / integer | `Int` | 送受信時にそれぞれ符号付き 8、16、32 ビットの範囲を確認 |
| long | `Int64` | Float を経由しない |
| float / double | `Float` | 非有限値の扱いはプロトコルに従う |
| blob | `Std.Bytes` の `Bytes` | JSON 内は Base64。生バイナリの HTTP 本文とは区別 |
| timestamp | `Std.Instant` の `Instant` | ミリ秒精度。精度を失う値は診断する |
| document | `Std.Dynamic` の `Dynamic` | JSON の null とキー欠落を区別 |
| list / map | `List[T]` / `Std.Map` の `Map[String, T]` | 独自の文字列キーは map 内だけ元の文字列を使う。数値などの非文字列キーは診断 |
| bigInteger / bigDecimal | 未対応の診断 | 丸めて別の数値型に変換しない |

- 名前付きの list / map は要素型を解決して展開する。
- structure は `pub type`、エラーは `pub error`、union は値を伴う `pub enum`。enum / intEnum は引数なしの列挙子にし、元の値への対応表を持つ。未知の列挙値は `Unknown(String)` または `Unknown(Int)` で維持する。union の未知のタグはタグ名と `Dynamic` を保持する。空の union や複数タグを受け取った場合は復号失敗。
- 操作の暗黙の Unit 入力は引数なし、Unit 出力は `()` とする。union 内の Unit は引数なしの列挙子。Smithy の Unit を型モジュールに再定義しない。
- 型名と列挙子は PascalCase、フィールド・操作・パスの各要素は snake_case。区切りはアンダースコア、小文字から大文字への境界、連続大文字の後に小文字が続く場合の最後の大文字の直前とする。例は `HTTPServer` → `http_server`、`userId` → `user_id`。サービスの公開名は有効なら元の綴りを維持する。
- ファイル名は[出力モジュールの指定](#出力モジュールの指定)に従う。import ではパスから復元したモジュール名を使う。Emela の予約語や識別子変換後の衝突は `CollisionAvoidance` で扱い、解決できない場合は両方の ID を診断する。

### 識別子の確定

1. 選択したサービスでの Smithy 名を取得してから表記を変換する。エラー判別子、メンバーの通信名、列挙値には生成名を使わない。
2. Emela の予約語と重なるフィールド・関数には `_value` を付ける。例は `type` → `type_value`。小文字がない型名は `Type` を末尾に付ける。先頭が数字の型名には `Type`、値名には `value_` を付ける。モジュール名が無効なら有効な module 指定を求める。
3. 名前を確定する前に、生成補助名（各 enum の未知値用 Unknown、各サービスの Client と ClientConfig）を予約する。モデル側の同じ宣言スコープで補助名と衝突する場合、補助名の末尾に 2 から順に空いている最小の数を付け、すべての参照に反映する。別モジュールの型名が重なる場合は修飾参照を使う。
   例えばモデルに `ClientError` がある場合は型モジュールで修飾し、ランタイムの共通エラーと区別する。
4. 同じ型モジュールのコンストラクターと衝突する列挙子には、所属する enum、intEnum、union の型名を先頭に付ける。
   その名前も使用済みなら末尾に 2 から順に空いている最小の数を付ける。
   通信値は変更しない。
5. その他の変換後の重複、空の識別子、無効な識別子は生成前の診断とする。文字列リテラル内の引用符、バックスラッシュ、改行、補間開始記号は Emela の構文に従ってエスケープする。

### AWS SDK の識別子

`awsSdk` が `true` のとき、次の衝突は通信値を維持したまま解決する。

- モデルの型名が `Option` などの組み込み名と重なる場合は `OptionValue` のように `Value` を付ける。
- `Bytes`、`Instant`、`Map`、`Dynamic` はモデルの名前を維持し、型モジュール内の標準型を `Instant.Instant` のように修飾する。
- `None`、`Some`、`True`、`False`、`Less`、`Equal`、`Greater`、`External`、`Self` と重なる列挙子や union のタグには `Value` を付ける。
  例えば `SELF` は `SelfValue` になり、元の文字列 `"SELF"` で送受信する。
- `Value` を付けた名前も使用済みなら、末尾に 2 から順に空いている最小の数を付ける。

## 同じ名前の型を区別する方法

別々の SDK に `Status` があっても、サービス専用のモジュールで区別する。生成する型名はどちらも `Status` のまま。Emela 0.29.2 は import で末尾のモジュール名を取り込むため、共通の `Types` という末尾を避ける。

| 対象サービス | 型の出力先 | 利用側での参照 |
| --- | --- | --- |
| `example.users#UserService` | `user_service_types.emel` | `UserServiceTypes.Status` |
| `example.orders#OrderService` | `order_service_types.emel` | `OrderServiceTypes.Status` |

```emel
import UserServiceTypes
import OrderServiceTypes

pub type Summary(user: UserServiceTypes.Status, order: OrderServiceTypes.Status)
```

1 サービス内では [Smithy 標準の rename](https://smithy.io/2.0/spec/service-types.html#disambiguating-shapes-with-rename) を適用し、元の shape ID で参照関係を保持する。namespace 由来の接頭辞やプラグイン独自の rename 設定は使わない。

同じ shape ID を 2 サービスが共有していても、各 SDK で生成した公称型は別の型になる。SDK 間で値を渡す場合は変換が必要になる。
