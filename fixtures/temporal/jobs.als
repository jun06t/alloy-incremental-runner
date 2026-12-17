// Jobs that are started, stopped and completed over time.
// Commands need different trace lengths to become SAT, and some are UNSAT at
// every length, so a batch mixes "SAT at length k" and "UNSAT at all lengths".
sig Job {}
var sig Running in Job {}
var sig Done in Job {}

fact Init { no Running and no Done }

pred start[j: Job] { j not in Running + Done and Running' = Running + j and Done' = Done }
pred stop[j: Job] { j in Running and Running' = Running - j and Done' = Done }
pred finish[j: Job] { j in Running and Running' = Running - j and Done' = Done + j }
pred skip { Running' = Running and Done' = Done }

fact Transitions { always (skip or some j: Job | start[j] or stop[j] or finish[j]) }

pred someRunning { eventually some Running }
pred someDone { eventually some Done }
pred twoDone { eventually #Done = 2 }
pred doneThenRunning { eventually (some Done and after some Running) }
pred restartAfterStop { some j: Job | eventually (stop[j] and eventually j in Running) }
pred runsForever { some j: Job | eventually always j in Running }
pred doneWithoutRunning { eventually (some j: Job | j in Done and historically j not in Running) }

assert DoneStaysDone { always all j: Job | j in Done implies always j in Done }
assert DoneWasRunning { always all j: Job | j in Done implies once j in Running }
assert NeverRunningAndDone { always no Running & Done }
assert AlwaysSomeRunningLater { always eventually some Running }
assert NothingEverDone { always no Done }

run someRunning for 3 but 4 steps expect 1
run someDone for 3 but 4 steps expect 1
run twoDone for 3 but 4 steps expect 0
run twoDone for 3 but 6 steps expect 1
run doneThenRunning for 3 but 4 steps expect 1
run restartAfterStop for 3 but 4 steps expect 1
run runsForever for 3 but 4 steps expect 1
run doneWithoutRunning for 3 but 4 steps expect 0
check DoneStaysDone for 3 but 4 steps expect 0
check DoneWasRunning for 3 but 4 steps expect 0
check NeverRunningAndDone for 3 but 4 steps expect 0
check AlwaysSomeRunningLater for 3 but 4 steps expect 1
check NothingEverDone for 3 but 4 steps expect 1
check NothingEverDone for 3 but 2 steps expect 0
check NothingEverDone for 3 but 3 steps expect 1
check NothingEverDone for 3 but 1 steps expect 0
