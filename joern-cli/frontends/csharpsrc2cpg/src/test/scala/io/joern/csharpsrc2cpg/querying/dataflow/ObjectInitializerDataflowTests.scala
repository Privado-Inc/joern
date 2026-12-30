package io.joern.csharpsrc2cpg.querying.dataflow

import io.joern.csharpsrc2cpg.testfixtures.CSharpCode2CpgFixture
import io.joern.dataflowengineoss.language.*
import io.shiftleft.semanticcpg.language.*

class ObjectInitializerDataflowTests extends CSharpCode2CpgFixture(withDataFlow = true) {

  "values in object and collection initializers" should {
    val cpg = code("""
        |using Mail;
        |
        |public class Person { public string Email { get; set; } }
        |public class Request { public string To { get; set; } public int Size { get; set; } }
        |
        |public class Sender
        |{
        |  private string _field;
        |  public void Library(Person person, Client client)
        |  {
        |    var to = person.Email.Trim();
        |    var options = new SendOptions { To = to };
        |    client.Library(options);
        |  }
        |  public void OwnClass(string source, Client client)
        |  {
        |    var request = new Request { To = source, Size = 1 };
        |    client.OwnClass(request);
        |  }
        |  public void Argument(string source, Client client)
        |  {
        |    client.Argument(new SendOptions("x") { To = source });
        |  }
        |  public void NestedCreation(string source, Client client)
        |  {
        |    client.NestedCreation(new Envelope { Body = new SendOptions { To = source } });
        |  }
        |  public void NestedInitializer(string source, Client client)
        |  {
        |    client.NestedInitializer(new Envelope { Body = { To = source } });
        |  }
        |  public void NestedList(string source, Client client)
        |  {
        |    client.NestedList(new Envelope { Tags = { "a", source } });
        |  }
        |  public void ListElement(string source, Client client)
        |  {
        |    client.ListElement(new List<string> { "a", source });
        |  }
        |  public void DictionaryPair(string source, Client client)
        |  {
        |    client.DictionaryPair(new Dictionary<string, string> { { "a", source } });
        |  }
        |  public void DictionaryIndex(string source, Client client)
        |  {
        |    client.DictionaryIndex(new Dictionary<string, string> { ["a"] = source });
        |  }
        |  public void FirstOfPair(string source, Client client)
        |  {
        |    client.FirstOfPair(new MultipartFormDataContent { { new StringContent(source), "email" } });
        |  }
        |  public void SameNameInNestedObject(string source, Client client)
        |  {
        |    client.SameNameInNestedObject(new Envelope { Name = source, Sender = new Envelope { Name = "admin" } });
        |  }
        |  public string To { get; set; }
        |  public void SameNameInOwnClass(string source, Client client)
        |  {
        |    var options = new SendOptions { To = source };
        |    client.SameNameInOwnClass(To);
        |  }
        |  public void Unrelated(string source, Client client)
        |  {
        |    var length = source.Length;
        |    client.Unrelated(new SendOptions { To = "admin" });
        |  }
        |}
        |""".stripMargin)

    def reached(method: String): Boolean = {
      val body    = cpg.method.nameExact(method).l
      val sources = body.parameter.nameExact("source").l ++ body.ast.isCall.code("person[.](get_)?Email.*").l
      sources should not be empty
      cpg.call.nameExact(method).argument.argumentIndex(1).reachableBy(sources).nonEmpty
    }

    List(
      "Library",
      "OwnClass",
      "Argument",
      "NestedCreation",
      "NestedInitializer",
      "NestedList",
      "ListElement",
      "DictionaryPair",
      "DictionaryIndex",
      "FirstOfPair",
      "SameNameInNestedObject"
    ).foreach { method =>
      s"reach a call on the created object: $method" in {
        reached(method) shouldBe true
      }
    }

    "not reach an object that does not hold them" in {
      reached("Unrelated") shouldBe false
      reached("SameNameInOwnClass") shouldBe false
    }
  }
}
