// A fact that declares a variable over a set. The shared CNF translates it (Kodkod
// skolemizes it at the top level of the shared formula), but checking a SAT answer
// evaluates the fact and fails. Each such command then runs with standard Alloy; the
// UNSAT commands keep their answers from the shared CNF.
sig Room {}
var sig On in Room {}

fact SomeRoomsExist { some rs: set Room | some rs }
fact { always (On' = On or some r: Room | On' = On + r) }

assert OnStaysOn { all r: Room | r in On implies after r in On }
assert OnGrows { always On in On' }

check OnStaysOn for 3 but 2 steps expect 0
check OnGrows for 3 but 2 steps expect 0
run SomeRoomTurnsOn { no On and after some On } for 3 but 2 steps
run AllRoomsOn { eventually On = Room } for 3 but 2 steps
