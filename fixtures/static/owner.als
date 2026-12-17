// Minimal static model from the PoC plan, plus commands that are always UNSAT,
// so that one batch mixes SAT and UNSAT results.
// expect 1 = SAT (run: instance found, check: counterexample found), expect 0 = UNSAT.
sig Item {}
one sig Owner { owns: set Item }

pred hasItem { some Owner.owns }
pred noItem { no Owner.owns }
pred hasAndNoItem { some Owner.owns and no Owner.owns }
pred ownsAll { Owner.owns = Item and some Item }

assert AlwaysHasItem { some Owner.owns }
assert OwnsSubsetOfItems { Owner.owns in Item }
assert OneOwner { one Owner }

run hasItem for 2 expect 1
run noItem for 2 expect 1
run hasAndNoItem for 2 expect 0
run ownsAll for 2 expect 1
check AlwaysHasItem for 2 expect 1
check OwnsSubsetOfItems for 2 expect 0
check OneOwner for 2 expect 0
