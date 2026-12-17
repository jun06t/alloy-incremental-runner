// A check whose assert declares a variable over a set ("all rs: set Room"), in a
// temporal model. Standard Alloy skolemizes its negation ("some rs: set Room") at the
// top level. On a shared CNF the goal is under its selector, so alloy-test runs such
// commands with standard Alloy and shares the CNF among the others.
sig Room {}
var sig On in Room {}

pred switchOn[rs: set Room] { On' = On + rs }
pred stutter { On' = On }
fact { always (stutter or some r: Room | switchOn[r]) }

assert SwitchedRoomsAreOn { all rs: set Room | switchOn[rs] implies rs in On' }
assert OneRoomIsOn { all r: lone Room | switchOn[r] implies r in On' }
assert OnStaysOn { all r: Room | r in On implies after r in On }
assert OnGrows { always On in On' }
assert NeverOn { always no On }

check SwitchedRoomsAreOn for 3 but 2 steps expect 0
check OneRoomIsOn for 3 but 2 steps expect 0
check OnStaysOn for 3 but 2 steps expect 0
check OnGrows for 3 but 2 steps expect 0
check NeverOn for 3 but 2 steps expect 1
