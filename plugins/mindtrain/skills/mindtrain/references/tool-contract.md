# Trainer MCP contract

## Configuration tools

- `get_mindtrain_configuration`: reports whether a private instance is configured without returning its Token.
- `configure_mindtrain_instance`: validates and saves a full MCP `url` and exactly one Token source: `tokenEnv` (environment variable name), `tokenFile` (absolute or `~` path to a file containing only the Token), or the deprecated `token`. The result reports `tokenSource` and never echoes the Token; a `token` argument adds a rotation `warning`. Prefer the terminal flow `python3 scripts/mindtrain_mcp_bridge.py --configure`, which reads the Token with hidden input.
- `get_mindtrain_configuration`: also performs a live Plugin/server compatibility check. `compatible_version_difference` is advisory; `incompatible_or_unavailable` blocks remote training until the reported component is upgraded. Training tools reuse a successful check for a few minutes and re-check after any failure.

## Results and errors

- `structuredContent` is always a JSON object. List results are wrapped as `{"items": [...]}`; other non-object values as `{"value": ...}`.
- Tool failures return `isError: true` and `structuredContent.error`. Training Core errors carry `httpStatus`, `code` (for example `question_version_conflict`), `message`, and any extra fields Core returned. Rejected arguments use `code: invalid_arguments` with a `details` list; correct them and call again.
- JSON-RPC errors are protocol failures: `-32602` for an unknown tool or malformed `tools/call` params, `-32601` for an unknown method, `-32010` for an incompatible Plugin, and `-32603` only for internal failures or Training Core being unreachable (the bridge retries writes on it with the same `idempotencyKey`).

## Training tools

- `create_training_session`: accepts optional `domainId` and `schedulerProvider`. Core uses the sole domain when exactly one exists, rejects an empty catalog with `no_training_domains`, and requires explicit selection with `training_domain_selection_required` when multiple domains exist. One Session is permanently scoped to one domain.
- `get_next_assignment`: accepts `sessionId`; returns `assignment`, `generation_required`, `no_available_items`, or `session_complete`. A generation request includes a mandatory `generationProfile` with the target question type, difficulty, and knowledge point.
- `submit_choice_answer`: accepts `assignmentId` and the user's unmodified `answer` text. Core accepts A–D (case-insensitive) or numeric aliases 1=A, 2=B, 3=C, 4=D, and stores the original input alongside normalized option IDs. The displayed answer prompt is unchanged.
- `reject_generated_question`: accepts the pending generated `assignmentId`; physically deletes the unanswered Assignment, QuestionVersion, and Question, and restores main-question new-item allowance.
- `record_interaction`: records a question or follow-up without consuming the assignment. `eventType` is one of `clarification_question` (default), `hint_requested`, `answer_challenge` (including reports of a flawed question), or `explanation_followup`.
- `create_candidate_question`: saves a complete temporary candidate for the owning session. A main candidate must match the issued `generationProfile`; Core rejects type or difficulty mismatches. Answered candidates become ordinary reusable questions.
- `get_question_revision_context`: requires only `questionId`; optional `assignmentId` can be answered or older-version, optional `expectedVersion` checks the current version. Returns current `version`, `question`, `status`, `sourceAssignmentVersion` and `sourceAssignmentStatus`. Use without the expected version for conflict recovery. Maintenance context includes answers; do not expose them in unanswered training presentations.
- `revise_saved_question`: creates an immutable next active version after explicit user approval. Send `questionId`, `expectedVersion`, changed fields, `reason`, and the source Assignment. Set `applyToPendingAssignment: true` to atomically make that still-pending Assignment present the new version; omission preserves the original version binding.
- `delete_saved_question`: accepts `questionId`, current `expectedVersion`, `reason` and optional `sourceAssignmentId`. Soft-deletes active questions, cancels pending assignments and releases their unconsumed new-item reservations. Returns `questionId`, `version`, `status`, `cancelledAssignmentCount`. Candidate rejection remains separate.
- `restore_saved_question`: accepts `questionId` and current `expectedVersion`; restores active eligibility with original review progress, without restoring cancelled assignments. Both lifecycle tools preserve historical scores and are idempotent with the same write key.
- `finish_training_session`: finishes a session.
- `get_learning_report`: returns a live daily snapshot (`todayCompletedMainQuestions`, `todayCorrectMainQuestions`, `todayAccuracy`, `todayReviewCompleted`, `todayNewItemsIntroduced`, `todayCompletedSessions`), backlog and `schedulerStatus`, content inventory (`reviewableQuestionCount`, `unseenQuestionCount`), and three mastery classifications. `newBudget` is a per-session policy limit; do not describe `newItemAllowance` as a daily remaining quota. `weakTopics` requires at least 2 attempts and mastery below 60; `strongTopics` requires at least 3 attempts and mastery at least 75; `insufficientEvidenceTopics` must be described as still accumulating evidence, not as weak or strong.
- `get_scheduler_backlog`: returns due backlog and new-item allowance, optionally filtered by `domainId`.

Assignment payloads intentionally exclude `correctOptionIds`, explanations, and sources. Keep the returned assignment ID until an answer succeeds. Every write tool accepts an optional `idempotencyKey`. The bridge generates one when omitted and retries transient failures with it; when an error still reports `idempotencyKey=<key>`, retry the same write with exactly that key so Core replays the original result instead of writing twice.

## Local reference tools

- `configure_reference_library`: saves a named absolute directory only in local Plugin configuration.
- `sync_reference_library`: incrementally extracts supported documents and refreshes the local FTS index.
- `get_reference_library_status`, `list_reference_libraries`, and `list_reference_documents`: inspect local configuration and sync warnings.
- `search_reference_library`: returns ranked snippets and source metadata; use it before reading content.
- `read_reference_document`: reads a bounded local excerpt. Requires `libraryId` and the indexed POSIX `relativePath` returned by search or listing; optional `offset` (characters, default 0) and `maxCharacters` (default 6000, capped at 20000). Returns source metadata, a `characters:<start>-<end>` locator, `content`, and `truncated`.
- `remove_reference_library`: removes only local configuration and indexes.

## Knowledge catalog tools

All catalog tools require the configured private instance Token.

- `list_knowledge_domains`: lists domains with root Topic, Topic, and active-question counts in `structuredContent.items`.
- `get_knowledge_catalog_tree`: returns the complete ordered Topic forest for one domain.
- `search_knowledge_topics`: searches topic names, descriptions, and keywords with optional domain filtering and cursor pagination.
- `get_knowledge_topic`: returns one Topic's path, children, relations, sources, coverage, and mastery.
- `preview_training_domain`: validates and saves an immutable proposal without changing active domains or topics. Use `originType: local_reference` with `libraryId`, or `originType: ai_dialogue` without it.
- `get_training_domain_draft`: returns the proposal, hash, validation warnings, conflicts, and diff.
- `confirm_training_domain`: requires the exact `proposalHash` and explicit user confirmation.
- `discard_training_domain_draft`: discards a proposal without changing the active catalog.

One draft targets exactly one new or existing domain and may contain multiple root Topics. Catalog payloads may include domain, topic hierarchy, topic relations, and source metadata. Never send an absolute local path or extracted document content. Legacy `*_knowledge_catalog_import` tools are compatibility aliases and should not be selected for new workflows.
