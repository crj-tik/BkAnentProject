## ADDED Requirements

### Requirement: Conversations SHALL contain private messages and independent works
The system SHALL persist owner-bound conversations separately from execution sessions. Ordinary chat and manual workbench commands SHALL NOT invent a Work. A conversation SHALL contain zero or multiple independent goals; the latest initiated goal determines its preview.
#### Scenario: An older goal completes while the user works on a newer one
- **WHEN** a verified result arrives for the older Work
- **THEN** its original card and results update without changing the latest Work, focus, active Run, or approval of the newer goal
#### Scenario: Separately owned conversations
- **WHEN** an authenticated principal supplies another owner's conversation ID
- **THEN** existence and contents are not disclosed

### Requirement: Commands SHALL derive intent from scoped authoritative context
The system SHALL resolve business references against the current authenticated source and use the current conversation only for goal context; an owner's explicitly scoped preference memory MAY be shared across their own conversations. An ambiguous target SHALL request clarification without business side effects.
#### Scenario: A broker requests publication of a manually registered listing
- **WHEN** the authorized broker unambiguously identifies the current draft and requests listing submission
- **THEN** the same domain command, expected version and permission checks as the workbench are used, without requiring any previous Work or conversation

### Requirement: Completion SHALL reflect actual goals and decisions
A submission receipt or generated sentence SHALL NOT establish a successful business outcome. Actual goal completion SHALL close work without a second approval. Only original decision nodes SHALL block continuation.
#### Scenario: Two of three target interviews were launched
- **WHEN** the goal requested launching three interviews and only two authoritative receipts succeeded
- **THEN** the result is partial, preserves each receipt, and a retry cannot relaunch either successful interview

### Requirement: Isolation and migration SHALL preserve evidence
The implementation SHALL leave V2 running during isolated development and preserve original work, session, run, message, artifact and approval identifiers and source data. Historical works without trustworthy grouping SHALL each map to a separate conversation.
#### Scenario: Legacy work with pending decision is migrated
- **WHEN** its authorized owner opens the corresponding conversation
- **THEN** it points to the original work and approval, not a newly created decision, and existing execution remains resumable
