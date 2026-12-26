--------------------------- MODULE OutboxStateMachine ---------------------------
(***************************************************************************)
(* Formal TLA+ specification of mugsun-starter-tx Transactional Outbox:    *)
(*   - JdbcOutboxStore (SELECT + CAS claimBatch, CAS markSent/Retry/Dead,  *)
(*                      stale PROCESSING recovery with retry increment)    *)
(*   - OutboxRelay     (pollOnce, publish, exponential backoff, DEAD cap)  *)
(*   - IdempotentConsumerGuard + JdbcProcessedEventStore (tx PK dedup)     *)
(*                                                                         *)
(* Adversarial fault model covered exhaustively by TLC:                    *)
(*   1. Multi-worker concurrent SELECT + CAS claimBatch interleavings      *)
(*   2. Worker hard crash (kill -9) before publish, after publish before   *)
(*      markSent, and after publish failure before markRetry/markDead      *)
(*   3. Slow worker GC pause across lease expiry (stale worker wakes up    *)
(*      and calls markSent/markRetry/markDead after another worker took    *)
(*      over the lock or already finished the event)                       *)
(*   4. Arbitrary duplicate and out-of-order network redelivery            *)
(*   5. Concurrent consumers racing on the same event with tx rollback     *)
(***************************************************************************)
EXTENDS Naturals, FiniteSets

CONSTANTS
    Events,       \* Set of committed outbox event IDs
    Workers,      \* Set of relay worker IDs
    Consumers,    \* Set of concurrent consumer instances in one consumer group
    MaxRetries    \* Maximum retries after initial attempt (total attempts = MaxRetries + 1)

VARIABLES
    \* --- Outbox DB table (sys_tx_outbox) ---
    status,          \* [Events -> {"PENDING", "PROCESSING", "SENT", "DEAD"}]
    retryCount,      \* [Events -> 0..(MaxRetries + 1)]
    ready,           \* [Events -> BOOLEAN] (models next_retry_at <= now)
    lockedBy,        \* [Events -> Workers \cup {"NONE"}]
    leaseExpired,    \* [Events -> BOOLEAN] (models locked_at < now - lockTimeoutMs)

    \* --- Relay worker local state (OutboxRelay + JdbcOutboxStore.claimBatch) ---
    wPc,             \* [Workers -> {"IDLE", "SELECTED", "CLAIMED", "PUBLISHED", "FAILED_PUB"}]
    wEvent,          \* [Workers -> Events \cup {"NONE"}]
    wSnapRetry,      \* [Workers -> 0..(MaxRetries + 1)]

    \* --- At-least-once network / broker channel ---
    everPublished,   \* [Events -> BOOLEAN] (once TRUE, arbitrary duplicates may arrive)

    \* --- Consumer DB (sys_tx_processed_event + business side-effect) ---
    processed,       \* [Events -> BOOLEAN]
    sideEffects,     \* [Events -> Nat] (count of committed business executions)
    cPc,             \* [Consumers -> {"IDLE", "IN_TX"}]
    cEvent,          \* [Consumers -> Events \cup {"NONE"}]

    \* --- Ghost variables for strengthening safety invariants ---
    maxRetrySeen,    \* [Events -> 0..(MaxRetries + 1)]
    backoffViolated  \* BOOLEAN

vars == <<status, retryCount, ready, lockedBy, leaseExpired,
          wPc, wEvent, wSnapRetry, everPublished,
          processed, sideEffects, cPc, cEvent,
          maxRetrySeen, backoffViolated>>

TypeOK ==
    /\ status \in [Events -> {"PENDING", "PROCESSING", "SENT", "DEAD"}]
    /\ retryCount \in [Events -> 0..(MaxRetries + 1)]
    /\ ready \in [Events -> BOOLEAN]
    /\ lockedBy \in [Events -> Workers \cup {"NONE"}]
    /\ leaseExpired \in [Events -> BOOLEAN]
    /\ wPc \in [Workers -> {"IDLE", "SELECTED", "CLAIMED", "PUBLISHED", "FAILED_PUB"}]
    /\ wEvent \in [Workers -> Events \cup {"NONE"}]
    /\ wSnapRetry \in [Workers -> 0..(MaxRetries + 1)]
    /\ everPublished \in [Events -> BOOLEAN]
    /\ processed \in [Events -> BOOLEAN]
    /\ sideEffects \in [Events -> 0..2]
    /\ cPc \in [Consumers -> {"IDLE", "IN_TX"}]
    /\ cEvent \in [Consumers -> Events \cup {"NONE"}]
    /\ maxRetrySeen \in [Events -> 0..(MaxRetries + 1)]
    /\ backoffViolated \in BOOLEAN

Init ==
    /\ status = [e \in Events |-> "PENDING"]
    /\ retryCount = [e \in Events |-> 0]
    /\ ready = [e \in Events |-> TRUE]
    /\ lockedBy = [e \in Events |-> "NONE"]
    /\ leaseExpired = [e \in Events |-> FALSE]
    /\ wPc = [w \in Workers |-> "IDLE"]
    /\ wEvent = [w \in Workers |-> "NONE"]
    /\ wSnapRetry = [w \in Workers |-> 0]
    /\ everPublished = [e \in Events |-> FALSE]
    /\ processed = [e \in Events |-> FALSE]
    /\ sideEffects = [e \in Events |-> 0]
    /\ cPc = [c \in Consumers |-> "IDLE"]
    /\ cEvent = [c \in Consumers |-> "NONE"]
    /\ maxRetrySeen = [e \in Events |-> 0]
    /\ backoffViolated = FALSE

\* ---------------------------------------------------------------------------
\* Relay & Store Transitions
\* ---------------------------------------------------------------------------

\* Step 1 of JdbcOutboxStore.claimBatch:
\* SELECT ... WHERE status = 'PENDING' AND next_retry_at <= now
SelectCandidate(w, e) ==
    /\ wPc[w] = "IDLE"
    /\ status[e] = "PENDING"
    /\ ready[e] = TRUE
    /\ wPc' = [wPc EXCEPT ![w] = "SELECTED"]
    /\ wEvent' = [wEvent EXCEPT ![w] = e]
    /\ wSnapRetry' = [wSnapRetry EXCEPT ![w] = retryCount[e]]
    /\ UNCHANGED <<status, retryCount, ready, lockedBy, leaseExpired,
                   everPublished, processed, sideEffects, cPc, cEvent,
                   maxRetrySeen, backoffViolated>>

\* Step 2 of JdbcOutboxStore.claimBatch (hardened CAS):
\* UPDATE ... SET status = 'PROCESSING', locked_by = w, locked_at = now
\* WHERE id = e AND status = 'PENDING' AND retry_count = wSnapRetry AND next_retry_at <= now
ClaimCas(w) ==
    /\ wPc[w] = "SELECTED"
    /\ LET e == wEvent[w] IN
       IF status[e] = "PENDING" /\ retryCount[e] = wSnapRetry[w] /\ ready[e] = TRUE THEN
           /\ status' = [status EXCEPT ![e] = "PROCESSING"]
           /\ lockedBy' = [lockedBy EXCEPT ![e] = w]
           /\ leaseExpired' = [leaseExpired EXCEPT ![e] = FALSE]
           /\ backoffViolated' = (backoffViolated \/ ~ready[e])
           /\ wPc' = [wPc EXCEPT ![w] = "CLAIMED"]
           /\ UNCHANGED <<retryCount, ready, wEvent, wSnapRetry, everPublished,
                          processed, sideEffects, cPc, cEvent, maxRetrySeen>>
       ELSE
           /\ wPc' = [wPc EXCEPT ![w] = "IDLE"]
           /\ wEvent' = [wEvent EXCEPT ![w] = "NONE"]
           /\ wSnapRetry' = [wSnapRetry EXCEPT ![w] = 0]
           /\ UNCHANGED <<status, retryCount, ready, lockedBy, leaseExpired,
                          everPublished, processed, sideEffects, cPc, cEvent,
                          maxRetrySeen, backoffViolated>>

\* OutboxRelay.pollOnce: publisher.publish(event) succeeds and emits onto broker
PublishSuccess(w) ==
    /\ wPc[w] = "CLAIMED"
    /\ wSnapRetry[w] <= MaxRetries
    /\ LET e == wEvent[w] IN
       /\ everPublished' = [everPublished EXCEPT ![e] = TRUE]
       /\ wPc' = [wPc EXCEPT ![w] = "PUBLISHED"]
       /\ UNCHANGED <<status, retryCount, ready, lockedBy, leaseExpired,
                      wEvent, wSnapRetry, processed, sideEffects, cPc, cEvent,
                      maxRetrySeen, backoffViolated>>

\* OutboxRelay.pollOnce: publisher.publish(event) throws RuntimeException
PublishFail(w) ==
    /\ wPc[w] = "CLAIMED"
    /\ wSnapRetry[w] <= MaxRetries
    /\ wPc' = [wPc EXCEPT ![w] = "FAILED_PUB"]
    /\ UNCHANGED <<status, retryCount, ready, lockedBy, leaseExpired,
                   wEvent, wSnapRetry, everPublished, processed, sideEffects,
                   cPc, cEvent, maxRetrySeen, backoffViolated>>

\* OutboxRelay.pollOnce: defensive guard if event already exceeded MaxRetries
MarkDeadExhausted(w) ==
    /\ wPc[w] = "CLAIMED"
    /\ wSnapRetry[w] > MaxRetries
    /\ LET e == wEvent[w] IN
       /\ IF status[e] = "PROCESSING" /\ lockedBy[e] = w THEN
              /\ status' = [status EXCEPT ![e] = "DEAD"]
              /\ lockedBy' = [lockedBy EXCEPT ![e] = "NONE"]
              /\ leaseExpired' = [leaseExpired EXCEPT ![e] = FALSE]
          ELSE
              UNCHANGED <<status, lockedBy, leaseExpired>>
       /\ wPc' = [wPc EXCEPT ![w] = "IDLE"]
       /\ wEvent' = [wEvent EXCEPT ![w] = "NONE"]
       /\ wSnapRetry' = [wSnapRetry EXCEPT ![w] = 0]
       /\ UNCHANGED <<retryCount, ready, everPublished, processed, sideEffects,
                      cPc, cEvent, maxRetrySeen, backoffViolated>>

\* JdbcOutboxStore.markSent: CAS on (status = PROCESSING AND locked_by = w)
MarkSent(w) ==
    /\ wPc[w] = "PUBLISHED"
    /\ LET e == wEvent[w] IN
       /\ IF status[e] = "PROCESSING" /\ lockedBy[e] = w THEN
              /\ status' = [status EXCEPT ![e] = "SENT"]
              /\ lockedBy' = [lockedBy EXCEPT ![e] = "NONE"]
              /\ leaseExpired' = [leaseExpired EXCEPT ![e] = FALSE]
          ELSE
              UNCHANGED <<status, lockedBy, leaseExpired>>
       /\ wPc' = [wPc EXCEPT ![w] = "IDLE"]
       /\ wEvent' = [wEvent EXCEPT ![w] = "NONE"]
       /\ wSnapRetry' = [wSnapRetry EXCEPT ![w] = 0]
       /\ UNCHANGED <<retryCount, ready, everPublished, processed, sideEffects,
                      cPc, cEvent, maxRetrySeen, backoffViolated>>

\* JdbcOutboxStore.markRetry / markDead: CAS on (status = PROCESSING AND locked_by = w)
MarkRetryOrDead(w) ==
    /\ wPc[w] = "FAILED_PUB"
    /\ LET e == wEvent[w]
           nextR == wSnapRetry[w] + 1 IN
       /\ IF status[e] = "PROCESSING" /\ lockedBy[e] = w THEN
              IF nextR > MaxRetries THEN
                  /\ status' = [status EXCEPT ![e] = "DEAD"]
                  /\ retryCount' = [retryCount EXCEPT ![e] = nextR]
                  /\ lockedBy' = [lockedBy EXCEPT ![e] = "NONE"]
                  /\ leaseExpired' = [leaseExpired EXCEPT ![e] = FALSE]
                  /\ maxRetrySeen' = [maxRetrySeen EXCEPT ![e] = IF nextR > @ THEN nextR ELSE @]
                  /\ UNCHANGED ready
              ELSE
                  /\ status' = [status EXCEPT ![e] = "PENDING"]
                  /\ retryCount' = [retryCount EXCEPT ![e] = nextR]
                  /\ ready' = [ready EXCEPT ![e] = FALSE]
                  /\ lockedBy' = [lockedBy EXCEPT ![e] = "NONE"]
                  /\ leaseExpired' = [leaseExpired EXCEPT ![e] = FALSE]
                  /\ maxRetrySeen' = [maxRetrySeen EXCEPT ![e] = IF nextR > @ THEN nextR ELSE @]
          ELSE
              UNCHANGED <<status, retryCount, ready, lockedBy, leaseExpired, maxRetrySeen>>
       /\ wPc' = [wPc EXCEPT ![w] = "IDLE"]
       /\ wEvent' = [wEvent EXCEPT ![w] = "NONE"]
       /\ wSnapRetry' = [wSnapRetry EXCEPT ![w] = 0]
       /\ UNCHANGED <<everPublished, processed, sideEffects, cPc, cEvent, backoffViolated>>

\* Worker hard crash (kill -9) mid-PROCESSING (before publish, after publish before markSent,
\* or after publish failure before markRetry/markDead)
CrashWorker(w) ==
    /\ wPc[w] \in {"CLAIMED", "PUBLISHED", "FAILED_PUB"}
    /\ wPc' = [wPc EXCEPT ![w] = "IDLE"]
    /\ wEvent' = [wEvent EXCEPT ![w] = "NONE"]
    /\ wSnapRetry' = [wSnapRetry EXCEPT ![w] = 0]
    /\ UNCHANGED <<status, retryCount, ready, lockedBy, leaseExpired,
                   everPublished, processed, sideEffects, cPc, cEvent,
                   maxRetrySeen, backoffViolated>>

\* Wall clock advances past locked_at + lockTimeoutMs (even if owner worker is still alive!)
LeaseExpire(e) ==
    /\ status[e] = "PROCESSING"
    /\ ~leaseExpired[e]
    /\ leaseExpired' = [leaseExpired EXCEPT ![e] = TRUE]
    /\ UNCHANGED <<status, retryCount, ready, lockedBy, wPc, wEvent, wSnapRetry,
                   everPublished, processed, sideEffects, cPc, cEvent,
                   maxRetrySeen, backoffViolated>>

\* JdbcOutboxStore.resetStaleProcessing(staleBefore, now, maxRetries):
\* Atomically increments retry_count; transitions directly to DEAD once > MaxRetries,
\* otherwise resets to PENDING ready for immediate retry.
ResetStale(e) ==
    /\ status[e] = "PROCESSING"
    /\ leaseExpired[e] = TRUE
    /\ LET nextR == retryCount[e] + 1 IN
       IF nextR > MaxRetries THEN
           /\ status' = [status EXCEPT ![e] = "DEAD"]
           /\ retryCount' = [retryCount EXCEPT ![e] = nextR]
           /\ lockedBy' = [lockedBy EXCEPT ![e] = "NONE"]
           /\ leaseExpired' = [leaseExpired EXCEPT ![e] = FALSE]
           /\ maxRetrySeen' = [maxRetrySeen EXCEPT ![e] = IF nextR > @ THEN nextR ELSE @]
           /\ UNCHANGED ready
       ELSE
           /\ status' = [status EXCEPT ![e] = "PENDING"]
           /\ retryCount' = [retryCount EXCEPT ![e] = nextR]
           /\ ready' = [ready EXCEPT ![e] = TRUE]
           /\ lockedBy' = [lockedBy EXCEPT ![e] = "NONE"]
           /\ leaseExpired' = [leaseExpired EXCEPT ![e] = FALSE]
           /\ maxRetrySeen' = [maxRetrySeen EXCEPT ![e] = IF nextR > @ THEN nextR ELSE @]
    /\ UNCHANGED <<wPc, wEvent, wSnapRetry, everPublished,
                   processed, sideEffects, cPc, cEvent, backoffViolated>>

\* Wall clock advances past next_retry_at backoff window
BackoffElapse(e) ==
    /\ status[e] = "PENDING"
    /\ ~ready[e]
    /\ ready' = [ready EXCEPT ![e] = TRUE]
    /\ UNCHANGED <<status, retryCount, lockedBy, leaseExpired, wPc, wEvent, wSnapRetry,
                   everPublished, processed, sideEffects, cPc, cEvent,
                   maxRetrySeen, backoffViolated>>

\* ---------------------------------------------------------------------------
\* IdempotentConsumerGuard + JdbcProcessedEventStore Transitions
\* ---------------------------------------------------------------------------

\* Consumer receives a (possibly duplicate / out-of-order) copy inside a DB tx.
\* PRIMARY KEY (consumer_group, event_id) ensures at most one active tx can insert
\* the dedup row for e; if already committed (processed[e]), tryMarkProcessed returns FALSE.
ConsumerTryAcquire(c, e) ==
    /\ cPc[c] = "IDLE"
    /\ everPublished[e] = TRUE
    /\ ~processed[e]
    /\ \A other \in Consumers : ~(cPc[other] = "IN_TX" /\ cEvent[other] = e)
    /\ cPc' = [cPc EXCEPT ![c] = "IN_TX"]
    /\ cEvent' = [cEvent EXCEPT ![c] = e]
    /\ UNCHANGED <<status, retryCount, ready, lockedBy, leaseExpired,
                   wPc, wEvent, wSnapRetry, everPublished, processed,
                   sideEffects, maxRetrySeen, backoffViolated>>

\* Duplicate delivery observed after processed[e] = TRUE: guard returns FALSE, 0 side effects
ConsumerSkipDuplicate(c, e) ==
    /\ cPc[c] = "IDLE"
    /\ everPublished[e] = TRUE
    /\ processed[e] = TRUE
    /\ UNCHANGED vars

\* Consumer business action succeeds and DB transaction commits dedup row + side effect atomically
ConsumerCommit(c) ==
    /\ cPc[c] = "IN_TX"
    /\ LET e == cEvent[c] IN
       /\ processed' = [processed EXCEPT ![e] = TRUE]
       /\ sideEffects' = [sideEffects EXCEPT ![e] = @ + 1]
       /\ cPc' = [cPc EXCEPT ![c] = "IDLE"]
       /\ cEvent' = [cEvent EXCEPT ![c] = "NONE"]
       /\ UNCHANGED <<status, retryCount, ready, lockedBy, leaseExpired,
                      wPc, wEvent, wSnapRetry, everPublished, maxRetrySeen, backoffViolated>>

\* Consumer business action throws or tx aborts: dedup row rolls back atomically with side effect
ConsumerRollback(c) ==
    /\ cPc[c] = "IN_TX"
    /\ cPc' = [cPc EXCEPT ![c] = "IDLE"]
    /\ cEvent' = [cEvent EXCEPT ![c] = "NONE"]
    /\ UNCHANGED <<status, retryCount, ready, lockedBy, leaseExpired,
                   wPc, wEvent, wSnapRetry, everPublished, processed,
                   sideEffects, maxRetrySeen, backoffViolated>>

\* Terminal stuttering step once all events reached SENT or DEAD and all workers/consumers are idle
Done ==
    /\ \A e \in Events : status[e] \in {"SENT", "DEAD"}
    /\ \A w \in Workers : wPc[w] = "IDLE"
    /\ \A c \in Consumers : cPc[c] = "IDLE"
    /\ UNCHANGED vars

Next ==
    \/ Done
    \/ \E w \in Workers, e \in Events : SelectCandidate(w, e)
    \/ \E w \in Workers : ClaimCas(w)
    \/ \E w \in Workers : PublishSuccess(w)
    \/ \E w \in Workers : PublishFail(w)
    \/ \E w \in Workers : MarkDeadExhausted(w)
    \/ \E w \in Workers : MarkSent(w)
    \/ \E w \in Workers : MarkRetryOrDead(w)
    \/ \E w \in Workers : CrashWorker(w)
    \/ \E e \in Events : LeaseExpire(e)
    \/ \E e \in Events : ResetStale(e)
    \/ \E e \in Events : BackoffElapse(e)
    \/ \E c \in Consumers, e \in Events : ConsumerTryAcquire(c, e)
    \/ \E c \in Consumers, e \in Events : ConsumerSkipDuplicate(c, e)
    \/ \E c \in Consumers : ConsumerCommit(c)
    \/ \E c \in Consumers : ConsumerRollback(c)

\* Pure Weak Fairness (WF): healthy progress steps eventually execute if continuously enabled
Fairness ==
    /\ \A e \in Events : WF_vars(LeaseExpire(e))
    /\ \A e \in Events : WF_vars(ResetStale(e))
    /\ \A e \in Events : WF_vars(BackoffElapse(e))
    /\ \A w \in Workers, e \in Events : WF_vars(SelectCandidate(w, e))
    /\ \A w \in Workers : WF_vars(ClaimCas(w))
    /\ \A w \in Workers : WF_vars(PublishSuccess(w) \/ PublishFail(w) \/ MarkDeadExhausted(w))
    /\ \A w \in Workers : WF_vars(MarkSent(w))
    /\ \A w \in Workers : WF_vars(MarkRetryOrDead(w))

Spec == Init /\ [][Next]_vars /\ Fairness

\* ---------------------------------------------------------------------------
\* Safety Invariants
\* ---------------------------------------------------------------------------

\* (a) No committed event is silently lost; terminal states satisfy exact postconditions
NoLostEvent ==
    \A e \in Events :
        /\ status[e] \in {"PENDING", "PROCESSING", "SENT", "DEAD"}
        /\ (status[e] = "SENT") => everPublished[e]
        /\ (status[e] = "DEAD") => (retryCount[e] = MaxRetries + 1)

\* Lock ownership consistency
LockOwnershipConsistent ==
    \A e \in Events :
        /\ (status[e] = "PROCESSING") <=> (lockedBy[e] \in Workers)
        /\ (status[e] /= "PROCESSING") => (lockedBy[e] = "NONE" /\ ~leaseExpired[e])

\* (b) Consumer business side-effect executes AT MOST ONCE per eventId (even under crashes & duplicates)
AtMostOnceSideEffect ==
    \A e \in Events :
        /\ sideEffects[e] <= 1
        /\ (sideEffects[e] = 1) <=> processed[e]

\* Retry count never regresses backwards and stays bounded by MaxRetries + 1
RetryCountMonotonic ==
    \A e \in Events :
        /\ retryCount[e] >= maxRetrySeen[e]
        /\ retryCount[e] <= MaxRetries + 1

\* No worker ever claims an event before its retry backoff window elapses
BackoffRespected == ~backoffViolated

\* ---------------------------------------------------------------------------
\* Liveness Properties (checked under pure Weak Fairness)
\* ---------------------------------------------------------------------------

\* Every committed event eventually reaches SENT or DEAD (even under repeated kill -9 crashes!)
EventuallyTerminates ==
    \A e \in Events : <>(status[e] \in {"SENT", "DEAD"})

\* No event remains permanently stuck in PROCESSING (zombie locks always recover)
ZombieEventuallyRecovers ==
    \A e \in Events : [](status[e] = "PROCESSING" => <>(status[e] \in {"PENDING", "SENT", "DEAD"}))

=============================================================================
