// Copy of domain-010.als with ONE expect value flipped on purpose (the first command).
// CompareEngines (and EngineComparisonTest) must report exactly that command as FAIL.
// An organisation with people, teams, projects and tasks: several sigs, fields
// and relational facts shared by all commands, so translation is a larger part
// of each command's cost.
abstract sig Status {}
one sig Open, Doing, Closed extends Status {}
sig Person { manager: lone Person, teams: set Team }
sig Team { lead: one Person, projects: set Project }
sig Project { owner: one Team, tasks: set Task, depends: set Project }
sig Task { assignee: lone Person, status: one Status, blockedBy: set Task, project: one Project }

fact Org {
  no p: Person | p in p.^manager
  all t: Team | t.lead in t.~teams
  all p: Project | p in p.owner.projects
  all t: Task | t in t.project.tasks
  all p: Project | p.tasks.project in p
  no ^depends & iden
  no ^blockedBy & iden
  all t: Task | t.blockedBy.project in t.project + t.project.^depends
  all t: Task | t.status = Closed implies t.blockedBy.status = Closed
  all t: Task | some t.assignee implies t.assignee in t.project.owner.~teams
}

pred p0 { some p: Project | #p.tasks = 1 and all t: p.tasks | t.status = Closed }
assert a1 { #Task >= 4 implies all t: Task | some t.assignee implies some t.assignee.teams }
assert a2 { #Task >= 3 implies all t: Task | some t.assignee implies some t.assignee.teams }
pred p3 { some p: Project | #p.tasks = 3 and all t: p.tasks | t.status = Closed }
assert a4 { #Project = 1 implies no p: Project | p in p.^depends }
pred p5 { some t: Team | #t.~teams = 0 and #t.projects = 0 }
pred p6 { some t: Task | #t.^blockedBy = 2 }
assert a7 { #Person >= 3 implies some p: Person | no p.manager }
pred p8 { some p: Person | #p.~manager = 1 and some p.teams }
assert a9 { all t: Task | #t.blockedBy <= 3 }

run p0 for 4 expect 1
check a1 for 4 expect 0
check a2 for 4 expect 0
run p3 for 4 expect 0
check a4 for 4 expect 0
run p5 for 4 expect 0
run p6 for 4 expect 1
check a7 for 4 expect 0
run p8 for 4 expect 1
check a9 for 4 expect 0
