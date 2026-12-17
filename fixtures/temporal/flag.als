// Minimal temporal model from the PoC plan.
// "N steps" in Alloy 6 means trace lengths 1..N.
one sig State { var active: lone Flag }
one sig Flag {}
fact { no State.active }
pred TurnOn { after some State.active }
assert InitiallyOff { no State.active }

run TurnOn for 2 but 2 steps expect 1
check InitiallyOff for 2 but 2 steps expect 0

// Fixed trace length (2..2) and a range that starts above 1.
run TurnOn for 2 but 2..2 steps expect 1
check InitiallyOff for 2 but 2..2 steps expect 0
pred OnThenOff { after (some State.active and after no State.active) }
run OnThenOff for 2 but 2..2 steps expect 1
run OnThenOff for 2 but 3..4 steps expect 1
run OnThenOff for 2 but 1..2 steps expect 1
