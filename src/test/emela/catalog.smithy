$version: "2"
namespace example

service Catalog {
    version: "2026-12-29"
    operations: [Update, Transfer, Remove]
}

@http(method: "POST", uri: "/items/{key+}?fixed=yes")
operation Update {
    input: UpdateInput
    output: UpdateOutput
    errors: [Missing, Invalid]
}
structure UpdateInput {
    @required @httpLabel key: String
    @httpQuery("tag") tags: Tags
    @httpQueryParams extra: Pairs
    @httpHeader("x-labels") labels: Tags
    @httpHeader("x-dates") dates: Dates
    @httpPrefixHeaders("x-meta-") metadata: Pairs
    @required item: Item
}
structure UpdateOutput {
    @httpResponseCode status: Integer
    @httpHeader("x-labels") labels: Tags
    @httpHeader("x-dates") dates: Dates
    @httpPrefixHeaders("x-meta-") metadata: Pairs
    @required item: Item
}
@error("client") @httpError(400)
structure Missing { @required message: String }
@error("client") @httpError(400)
structure Invalid { @required message: String }

list Dates { member: Timestamp }
list Tags { member: String }
map Pairs { key: String, value: String }
@sparse list Entries { member: String }
@sparse map Options { key: String, value: String }
enum State { ACTIVE = "on"
}
intEnum Priority { HIGH = 10
}
union Choice {
    text: String
    empty: Unit
}
string Name
structure Item {
    @jsonName("display") @required title: Name
    state: State
    priority: Priority
    choice: Choice
    count: Integer = 42
    tiny: Byte
    shortValue: Short
    serial: Long
    price: Double
    created: Timestamp
    data: Blob
    entries: Entries
    options: Options
    details: Document
}
@http(method: "POST", uri: "/files")
operation Transfer {
    input: Payload
    output: Payload
}
structure Payload { @required @httpPayload data: Blob }

@idempotent
@http(method: "DELETE", uri: "/remove", code: 204)
operation Remove {}
