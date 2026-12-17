// Integers, exact and "but" scopes, a parameterised predicate, a function,
// and commands without "expect" (standard symmetry breaking stays on).
abstract sig Account { balance: one Int }
sig Savings, Checking extends Account {}
one sig Bank { accounts: set Account }

fact Positive { all a: Account | a.balance >= 0 }
fact AllInBank { Account = Bank.accounts }

pred rich[a: Account] { a.balance > 5 }
pred total[n: Int] { (sum a: Account | a.balance) = n }
fun richOnes: set Account { { a: Account | a.balance > 3 } }

assert NoNegative { no a: Account | a.balance < 0 }
assert SavingsAreRich { all s: Savings | s.balance > 3 }
assert SumNonNegative { (sum a: Account | a.balance) >= 0 }

run rich for 3 expect 1
run total for 3
run { total[6] and #Account = 2 } for 3 but exactly 1 Savings, exactly 1 Checking
run { some richOnes and no Savings } for 3 but exactly 1 Savings expect 0
check NoNegative for 3
check SavingsAreRich for 3 expect 1
check SumNonNegative for 3 but 5 Int
check SumNonNegative for 3 but 3 Int
check NoNegative for 3 but exactly 2 Savings expect 0
