$version: "2"

namespace example.users

service UserService {
    version: "2026-01-01"
    operations: [GetUser]
}

@http(method: "GET", uri: "/users/{id}", code: 200)
@readonly
operation GetUser {
    input: GetUserInput
    output: GetUserOutput
    errors: [UserNotFound]
}

structure GetUserInput {
    @required
    @httpLabel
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

@httpError(404)
@error("client")
structure UserNotFound {
    @required
    message: String
}
