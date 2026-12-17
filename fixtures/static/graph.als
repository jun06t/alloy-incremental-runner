// Directed graphs with a fact, predicates with parameters, a function and
// util/ordering. Commands use two different scopes, so they form two groups.
open util/ordering[Node] as ord

sig Node { edges: set Node }

fact NoSelfLoops { no iden & edges }

pred acyclic { no ^edges & iden }
pred connected { all disj a, b: Node | b in a.^(edges + ~edges) }
pred isTree { acyclic and connected and all n: Node | lone edges.n }
pred reach[a, b: Node] { b in a.^edges }
pred totalSucc { all n: Node | some n.edges }
pred forwardOnly { all n: Node, m: n.edges | ord/lt[n, m] }
fun roots: set Node { Node - Node.edges }

assert TreeHasRoot { isTree and some Node implies some roots }
assert AcyclicHasRoot { acyclic and some Node implies some roots }
assert TotalSuccIsCyclic { totalSucc and some Node implies not acyclic }
assert ForwardIsAcyclic { forwardOnly implies acyclic }
assert ConnectedIsAcyclic { connected implies acyclic }

run acyclic for 4 expect 1
run isTree for 4 expect 1
run reach for 4 expect 1
run { totalSucc and acyclic and some Node } for 4 expect 0
run forwardOnly for 4 expect 1
run roots for 4 expect 1
check TreeHasRoot for 4 expect 0
check AcyclicHasRoot for 4 expect 0
check TotalSuccIsCyclic for 4 expect 0
check ForwardIsAcyclic for 4 expect 0
check ConnectedIsAcyclic for 4 expect 1

run acyclic for 3 expect 1
run { totalSucc and acyclic and some Node } for 3 expect 0
check ConnectedIsAcyclic for 3 expect 1
