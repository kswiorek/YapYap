## Test Writing

### Test Behavior

Focus on what code does, not how it does it, to allow safe refactoring.

### Clear Names

Use descriptive names explaining what's tested and expected (`shouldReturnErrorWhenUserNotFound`).

### Common First

A test lives in `commonTest` unless what it checks exists on only one platform: a platform's own implementation (an
`actual`, a keystore, a system service) or the build itself (the governance tests read the sources). A test that needs a
platform only for its setup gets that setup through an `expect` fixture (`PlatformTestFixtures`) and stays common. A
platform's test covers only what its implementation adds, not the shared rules again.

### Fake What Is Outside, Use the Real Stores

Replace the network, the operating system and other services with test doubles. Don't replace the database where its
rules matter (visibility, ordering, uniqueness, foreign keys): `TestStores` opens the app's real stores over a fresh
in-memory database. A fake store is fine only where the test doesn't depend on those rules, such as making a write fail.

### Fast Execution

Keep unit tests fast (milliseconds) so developers run them frequently.

### Risk-Based Testing

Prioritize testing based on business criticality and likelihood of bugs.

### Balance Coverage and Velocity

Adjust test coverage based on project needs and team workflow.

### Critical Path Focus

Ensure core user workflows and critical business logic are well-tested.

### Appropriate Depth

Match edge case testing to the risk profile of the code.
