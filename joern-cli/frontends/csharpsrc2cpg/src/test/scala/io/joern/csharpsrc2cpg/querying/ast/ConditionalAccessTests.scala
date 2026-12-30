package io.joern.csharpsrc2cpg.querying.ast

import io.joern.csharpsrc2cpg.testfixtures.CSharpCode2CpgFixture
import io.shiftleft.codepropertygraph.generated.nodes.{Call, Identifier}
import io.shiftleft.codepropertygraph.generated.{DispatchTypes, Operators}
import io.shiftleft.semanticcpg.language.*

class ConditionalAccessTests extends CSharpCode2CpgFixture {

  "`this?.Bar` assigned to a variable" should {
    val cpg = code("""
        |class Foo
        |{
        | int Bar = 1;
        | void DoStuff()
        | {
        |   var x = this?.Bar;
        | }
        |}
        |
        |""".stripMargin)

    "be lowered as a field access `this.Bar`" in {
      inside(cpg.fieldAccess.where(_.fieldIdentifier.canonicalNameExact("Bar")).l) { case fieldAccess :: Nil =>
        fieldAccess.methodFullName shouldBe Operators.fieldAccess
        fieldAccess.dispatchType shouldBe DispatchTypes.STATIC_DISPATCH
        fieldAccess.referencedMember.l shouldBe cpg.member("Bar").l
      }
    }

    "assigned variable has correct properties" in {
      inside(cpg.assignment.where(_.target.isIdentifier.nameExact("x")).l) { case assign :: Nil =>
        assign.code shouldBe "x = this?.Bar"
        assign.typeFullName shouldBe "System.Int32"
        assign.target.start.isIdentifier.typeFullName.headOption shouldBe Some("System.Int32")
      }
    }
  }

  "`this?.Bar?.Baz` assigned to a variable" should {
    val cpg = code("""
        |class Foo
        |{
        | Foo Bar;
        | Foo Baz;
        | void DoStuff()
        | {
        |   var x = this?.Bar?.Baz;
        | }
        |}
        |
        |""".stripMargin)

    "be lowered as a field access `this.Bar.Baz`" in {
      inside(cpg.fieldAccess.where(_.fieldIdentifier.canonicalNameExact("Baz")).l) { case bazFieldAccess :: Nil =>
        bazFieldAccess.methodFullName shouldBe Operators.fieldAccess
        bazFieldAccess.dispatchType shouldBe DispatchTypes.STATIC_DISPATCH
        bazFieldAccess.referencedMember.l shouldBe cpg.member("Baz").l

        inside(bazFieldAccess.arguments(1).isCall.isFieldAccess.l) { case barFieldAccess :: Nil =>
          barFieldAccess.methodFullName shouldBe Operators.fieldAccess
          barFieldAccess.dispatchType shouldBe DispatchTypes.STATIC_DISPATCH
          barFieldAccess.referencedMember.l shouldBe cpg.member("Bar").l
        }
      }
    }

    "assigned variable has correct properties" in {
      inside(cpg.identifier.nameExact("x").argumentIndex(1).inCall.isAssignment.l) { case assign :: Nil =>
        assign.code shouldBe "x = this?.Bar?.Baz"
        assign.typeFullName shouldBe "Foo"
        assign.target.start.isIdentifier.typeFullName.headOption shouldBe Some("Foo")
      }
    }
  }

  "`this?.Bar()`" should {
    val cpg = code("""
        |class Foo
        |{
        | int Bar() { return 1; }
        | void DoStuff()
        | {
        |   this?.Bar();
        | }
        |}
        |""".stripMargin)

    "be lowered as a call to `Bar()` with receiver `this`" in {
      inside(cpg.call.nameExact("Bar").l) { case bar :: Nil =>
        bar.methodFullName shouldBe "Foo.Bar:System.Int32()"
        bar.receiver.l shouldBe bar.argument.argumentIndex(0).l
        bar.argument.argumentIndexGt(0) shouldBe empty
        inside(bar.argument(0)) { case thisArg: Identifier =>
          thisArg.code shouldBe "this"
          thisArg.typeFullName shouldBe "Foo"
        }
      }
    }
  }

  "`this?.Bar()?.Baz()`" should {
    val cpg = code("""
        |class Foo
        |{
        | Foo Bar() { return null; }
        | Foo Baz() { return null; }
        | void DoStuff()
        | {
        |   this?.Bar()?.Baz();
        | }
        |}
        |""".stripMargin)

    "have correct properties and arguments to `Baz()`" in {
      inside(cpg.call.nameExact("Baz").l) { case baz :: Nil =>
        baz.methodFullName shouldBe "Foo.Baz:Foo()"
        baz.receiver.l shouldBe baz.argument.argumentIndex(0).l
        baz.argument.argumentIndexGt(0) shouldBe empty
        baz.argument(0).start.isCall.methodFullName.l shouldBe List("Foo.Bar:Foo()")
      }
    }
  }

  "`this?.Bar.Baz` assigned to a variable" should {
    val cpg = code("""
        |class Foo
        |{
        | Foo Bar;
        | Foo Baz;
        | void DoStuff()
        | {
        |   var x = this?.Bar.Baz;
        | }
        |}
        |""".stripMargin)

    "be lowered as a field access `this.Bar.Baz`" in {
      inside(cpg.fieldAccess.where(_.fieldIdentifier.canonicalNameExact("Baz")).l) { case bazFieldAccess :: Nil =>
        bazFieldAccess.methodFullName shouldBe Operators.fieldAccess
        bazFieldAccess.dispatchType shouldBe DispatchTypes.STATIC_DISPATCH
        bazFieldAccess.referencedMember.l shouldBe cpg.member("Baz").l

        inside(bazFieldAccess.arguments(1).isCall.isFieldAccess.l) { case barFieldAccess :: Nil =>
          barFieldAccess.methodFullName shouldBe Operators.fieldAccess
          barFieldAccess.dispatchType shouldBe DispatchTypes.STATIC_DISPATCH
          barFieldAccess.referencedMember.l shouldBe cpg.member("Bar").l
        }
      }
    }

    "assigned variable has correct properties" in {
      inside(cpg.assignment.where(_.target.isIdentifier.nameExact("x")).l) { case assign :: Nil =>
        assign.code shouldBe "x = this?.Bar.Baz"
        assign.typeFullName shouldBe "Foo"
        assign.target.start.isIdentifier.typeFullName.headOption shouldBe Some("Foo")
      }
    }
  }

  "`this?.Bar(0)?.Baz()?.Quux()`" should {
    val cpg = code("""
        |class Foo
        |{
        | Foo Bar(int x) { return null; }
        | Foo Baz() { return null; }
        | Foo Quux() { return null; }
        | void DoStuff()
        | {
        |   this?.Bar(0)?.Baz()?.Quux();
        | }
        |}
        |
        |""".stripMargin)

    "have correct properties and arguments to `Quux()`" in {
      inside(cpg.call.nameExact("Quux").l) { case quux :: Nil =>
        quux.methodFullName shouldBe "Foo.Quux:Foo()"
        quux.receiver.l shouldBe quux.argument.argumentIndex(0).l
        quux.argument.argumentIndexGt(0) shouldBe empty
        quux.argument(0) shouldBe cpg.call.nameExact("Baz").head
      }
    }

    "have correct properties and arguments to `Baz()`" in {
      inside(cpg.call.nameExact("Baz").l) { case baz :: Nil =>
        baz.methodFullName shouldBe "Foo.Baz:Foo()"
        baz.receiver.l shouldBe baz.argument.argumentIndex(0).l
        baz.argument.argumentIndexGt(0) shouldBe empty
        baz.argument(0) shouldBe cpg.call.nameExact("Bar").head
      }
    }

    "have correct properties and arguments to `Bar()`" in {
      inside(cpg.call.nameExact("Bar").l) { case bar :: Nil =>
        bar.methodFullName shouldBe "Foo.Bar:Foo(System.Int32)"
        bar.receiver.l shouldBe bar.argument.argumentIndex(0).l
        bar.argument.argumentIndexGt(0).size shouldBe 1
        bar.argument(1) shouldBe cpg.literal("0").head
        bar.argument(0) shouldBe cpg.identifier("this").head
      }
    }
  }

  /** A file is dropped as a whole if one of its expressions cannot be read, so the last statement has to be there. */
  private def codeInMethod(statement: String) =
    code(s"""
        |class Foo
        |{
        | void DoStuff(Request request, string email)
        | {
        |   $statement
        |   Console.WriteLine("last");
        | }
        |}
        |""".stripMargin)

  "`request?.Query[\"id\"]`" should {
    val cpg = codeInMethod("var x = request?.Query[\"id\"];")

    "be lowered as `request.Query[\"id\"]`" in {
      inside(cpg.call.nameExact(Operators.indexAccess).l) { case indexAccess :: Nil =>
        indexAccess.code shouldBe "request?.Query[\"id\"]"
        indexAccess.argument(2).code shouldBe "\"id\""
        inside(indexAccess.argument(1)) { case query: Call =>
          query.name shouldBe Operators.fieldAccess
          query.code shouldBe "request?.Query"
          query.argument(1).start.isIdentifier.name.l shouldBe List("request")
        }
      }
    }

    "keep the rest of the file" in {
      cpg.literal.codeExact("\"last\"").size shouldBe 1
    }
  }

  "`request?[0]?.Name`" should {
    val cpg = codeInMethod("var x = request?[0]?.Name;")

    "be lowered as `request[0].Name`" in {
      inside(cpg.fieldAccess.where(_.fieldIdentifier.canonicalNameExact("Name")).l) { case name :: Nil =>
        inside(name.argument(1)) { case indexAccess: Call =>
          indexAccess.name shouldBe Operators.indexAccess
          indexAccess.argument(1).start.isIdentifier.name.l shouldBe List("request")
          indexAccess.argument(2).code shouldBe "0"
        }
      }
      cpg.literal.codeExact("\"last\"").size shouldBe 1
    }
  }

  "`request?.User!.Email`" should {
    val cpg = codeInMethod("var x = request?.User!.Email;")

    "be lowered as `request.User.Email`" in {
      inside(cpg.fieldAccess.where(_.fieldIdentifier.canonicalNameExact("Email")).l) { case access :: Nil =>
        inside(access.argument(1)) { case user: Call =>
          user.name shouldBe Operators.fieldAccess
          user.argument(1).start.isIdentifier.name.l shouldBe List("request")
        }
      }
      cpg.literal.codeExact("\"last\"").size shouldBe 1
    }
  }

  "`request?.Handler()(email)`" should {
    val cpg = codeInMethod("request?.Handler()(email);")

    "be lowered as a call of the returned delegate" in {
      inside(cpg.call.nameExact("Invoke").l) { case invoke :: Nil =>
        invoke.argument(0).start.isCall.name.l shouldBe List("Handler")
        invoke.argument(1).start.isIdentifier.name.l shouldBe List("email")
      }
      cpg.literal.codeExact("\"last\"").size shouldBe 1
    }
  }

  "`request?.Items.Add(email)`" should {
    val cpg = codeInMethod("request?.Items.Add(email);")

    "keep the member before the call" in {
      inside(cpg.call.nameExact("Add").l) { case add :: Nil =>
        add.argument(0).code shouldBe "request?.Items"
        add.argument(1).start.isIdentifier.name.l shouldBe List("email")
      }
    }
  }

  "calls of an expression that is not a name" should {
    "keep the member that is read from the result of a generic method" in {
      val cpg = codeInMethod("var x = Get<User>(email).Name;")
      inside(cpg.fieldAccess.where(_.fieldIdentifier.canonicalNameExact("Name")).l) { case name :: Nil =>
        name.argument(1).start.isCall.name.l shouldBe List("Get")
      }
      cpg.literal.codeExact("\"last\"").size shouldBe 1
    }

    "pass the arguments to a delegate that is stored in a collection" in {
      val cpg = codeInMethod("var x = handlers[\"k\"](email).Name;")
      inside(cpg.call.nameExact("Invoke").l) { case invoke :: Nil =>
        invoke.argument(0).start.isCall.name.l shouldBe List(Operators.indexAccess)
        invoke.argument(1).start.isIdentifier.name.l shouldBe List("email")
      }
      cpg.literal.codeExact("\"last\"").size shouldBe 1
    }
  }

}
