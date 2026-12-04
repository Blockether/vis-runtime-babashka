---- MODULE ExtensionBinding ----

VARIABLE b

Levels == {"new", "ready", "bound"}
Outcomes == {"none", "hello", "bound", "ran", "bad-hello", "bad-bind", "bad-target"}
Checks == {"locator", "classpath", "var", "macro", "function", "file"}

Init == b = [level |-> "new", badHello |-> FALSE, badLevel |-> FALSE,
             invalidBinding |-> {}, missingTarget |-> FALSE, reply |-> "none"]

TypeOK == /\ b.level \in Levels /\ b.invalidBinding \subseteq Checks /\ b.reply \in Outcomes
          /\ \A bit \in {b.badHello, b.badLevel, b.missingTarget}: bit \in BOOLEAN

HelloWith(roleAndVersion, checkNew) ==
    b' = IF roleAndVersion /\ (~checkNew \/ b.level = "new")
         THEN [b EXCEPT !.level = "ready", !.reply = "hello", !.badHello = @ \/ b.level # "new"]
         ELSE [b EXCEPT !.reply = "bad-hello"]

Hello == \E valid \in BOOLEAN: HelloWith(valid, TRUE)

BindWith(failed, checkReady, ignored) ==
    b' = IF (~checkReady \/ b.level = "ready") /\ failed \subseteq ignored
         THEN [b EXCEPT !.level = "bound", !.reply = "bound",
                        !.badLevel = @ \/ b.level # "ready", !.invalidBinding = @ \cup failed]
         ELSE [b EXCEPT !.reply = "bad-bind"]

Bind == \E failed \in SUBSET Checks: BindWith(failed, TRUE, {})

InvokeWith(hasHandler, checkTarget) ==
    b' = IF b.level = "bound" /\ (~checkTarget \/ hasHandler)
         THEN [b EXCEPT !.reply = IF hasHandler THEN "ran" ELSE "bad-target",
                        !.missingTarget = @ \/ ~hasHandler]
         ELSE [b EXCEPT !.reply = "bad-target"]

Invoke == \E found \in BOOLEAN: InvokeWith(found, TRUE)
Next == Hello \/ Bind \/ Invoke
Spec == Init /\ [][Next]_b

HelloOnlyOnce == ~b.badHello
BindOnlyFromReady == ~b.badLevel
BindValidLocator == "locator" \notin b.invalidBinding
BindValidClasspath == "classpath" \notin b.invalidBinding
BindFunctionNotMacro == "macro" \notin b.invalidBinding
BindLocalHandler == "file" \notin b.invalidBinding
InvokeOnlyBoundTarget == ~b.missingTarget /\ (b.reply = "ran" => b.level = "bound")
====
