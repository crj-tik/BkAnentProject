# studio-workspace-api Specification

## Purpose
Expose durable, owner-bound workspaces that aggregate existing supervisor execution and business artifacts, allowing authorized users to restore ongoing work without creating a second orchestration engine.
## Requirements
### Requirement: Work SHALL be durable and owner bound
The API SHALL persist work context, run/message/artifact associations and whitelisted UI preferences, and enforce current principal ownership on all reads and writes.

#### Scenario: Another user knows a work ID
- **WHEN** that user requests the work or a linked private result
- **THEN** access is denied without revealing its content or counts

### Requirement: Work commands SHALL retain request identity
Work creation and run submission SHALL return the existing receipt for identical retries and reject reuse with different content. NEW and CONTINUE SHALL preserve existing runner policy boundaries.

#### Scenario: Submission response is lost
- **WHEN** the same owner repeats an identical request ID and payload
- **THEN** the API returns its prior accepted submission instead of creating another run

### Requirement: Recovery SHALL distinguish context and presentation versions
Context changes SHALL use expectedContextRevision, preserve prior snapshots and indicate affected results; UI-state SHALL use an independent revision. History SHALL be paginated within authorized scope.

#### Scenario: Context update races with another tab
- **WHEN** a stale expectedContextRevision is submitted
- **THEN** the API returns a conflict and the current revision without silently overwriting conditions

#### Scenario: Find an existing work or an actionable decision
- **WHEN** the current principal searches work history or requests outstanding decisions
- **THEN** work history SHALL use owner-scoped keyword and cursor pagination; actionable decisions SHALL use their existing separately authorized and paginated endpoints
- **AND** unsupported combined filters SHALL be rejected rather than silently ignored; absence of a decision flag in a work summary SHALL NOT mean that the work has no pending decision
- **AND** the actionable decision SHALL remain associated with its actual run and approval node; searching or viewing a work summary SHALL NOT authorize a decision
