// Runner fixture: some expect values are wrong on purpose, and
// fixtures/runner/known-failures.txt lists some of them.
// Expected alloy-test results (see scripts/test.sh):
//   EveryBookHasLoan  FAIL   check finds a counterexample (SAT) but expects UNSAT
//   NoDoubleLoan      PASS
//   LoanExists        XFAIL  expects UNSAT, is SAT  (listed)
//   NoLoanAtAll       XPASS  expects SAT, is SAT    (listed although it passes)
//   OverdueNeedsLoan  PASS
//   ImpossibleLoan    FAIL   expects SAT, is UNSAT (no solution file)
sig Book {}
sig Member { loans: set Book }
sig Overdue in Book {}

fact OneBorrower { all b: Book | lone loans.b }
fact OverdueIsLent { Overdue in Member.loans }

assert EveryBookHasLoan { all b: Book | some loans.b }
assert NoDoubleLoan { all b: Book | lone loans.b }
assert OverdueNeedsLoan { all b: Overdue | some loans.b }

pred LoanExists { some loans }
pred NoLoanAtAll { no loans }
pred ImpossibleLoan { some b: Book | #loans.b > 1 }

check EveryBookHasLoan for 3 expect 0
check NoDoubleLoan for 3 expect 0
run LoanExists for 3 expect 0
run NoLoanAtAll for 3 expect 1
check OverdueNeedsLoan for 3 expect 0
run ImpossibleLoan for 3 expect 1
