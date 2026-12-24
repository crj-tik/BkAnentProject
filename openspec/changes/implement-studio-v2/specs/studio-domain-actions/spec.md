## Purpose

Provide controlled business action receipts and immutable previews that connect the work canvas to existing domain services and approvals, preserving precise scope and honest provider execution outcomes.

## ADDED Requirements

### Requirement: Domain actions SHALL be authorized and idempotent
The API SHALL validate principal, target scope, context/result versions and action availability, with recoverable receipts for repeated submissions and explicit unknown outcomes.

#### Scenario: Client supplies a different action payload under one request ID
- **WHEN** that conflicting request is submitted
- **THEN** the API rejects it without performing another business action

### Requirement: Approval SHALL bind the actual business snapshot
Controlled side effects SHALL bind immutable plan/content/material versions in actual hashed invocation arguments. Approval callback version SHALL come from pendingApproval.subjectVersion rather than artifact or context versions.

#### Scenario: Content changes after a publish plan is prepared
- **WHEN** the old plan is confirmed for execution
- **THEN** it is rejected as stale instead of publishing dynamically resolved latest content

### Requirement: Provider and evidence limits SHALL remain visible
The API SHALL preserve the current Marketing application and internal queue boundary without exposing retired account-based publication, contract or settlement actions. An accepted application, an original queue attempt with unknown outcome, a genuine internal Broker acknowledgment and an external publication SHALL NOT be treated as equivalent. Historical contract status and protected media or files SHALL NOT be represented as current clause evidence or external execution.

#### Scenario: Internal queue provider is not configured
- **WHEN** a user tries to confirm internal enqueue without an enabled, available provider
- **THEN** the operation SHALL NOT create a new delivery or claim success

#### Scenario: Workbench and dialogue use the same authorized marketing flow
- **WHEN** the original applicant explicitly submits an exact approved draft and a named operator with current authority for the original department confirms the associated frozen application
- **THEN** both surfaces SHALL use the same current domain operations, preserving the original key and receipt without granting cross-actor access or sending to an external platform

#### Scenario: The old generic Studio action is requested
- **WHEN** a caller requests a new generic publish-plan command
- **THEN** the retired command SHALL be unavailable and SHALL NOT write a plan, confirm an application or enqueue a message

#### Scenario: Existing private business files and bound media task projections
- **WHEN** an authenticated caller registers, uploads or reads an existing business-domain file, or queries a media batch in the existing material workflow
- **THEN** the current domain SHALL enforce the exact actor, resource, applicable version and operation boundaries; a Studio work or artifact identifier SHALL NOT grant access to a private file, unbound media task or provider URL
- **AND** an old Studio media result SHALL expose only its safe historical status, without treating that status as live generation, file access or authority to execute
- **AND** this edition SHALL NOT introduce a generic Studio attachment store; actual target media storage readiness and deployment remain separate from task projection acceptance
