package io.joern.php2cpg.passes

import io.joern.php2cpg.testfixtures.PhpCode2CpgFixture
import io.shiftleft.codepropertygraph.generated.Operators
import io.shiftleft.semanticcpg.language.*

class PhpPropertyReceiverTypeRecoveryTests extends PhpCode2CpgFixture(withPostProcessing = true) {
  "calls on object properties" should {
    lazy val cpg = code("""
      |<?php
      |namespace App;
      |use Vendor\SendGrid as MailClient;
      |use Vendor\DogStatsd as MetricsClient;
      |
      |function send($payload) {}
      |send(null);
      |
      |class Service {
      |    protected MailClient $transport;
      |    private ?MetricsClient $metrics;
      |    private MailClient|MetricsClient $ambiguous;
      |    private int $counter;
      |
      |    public function dispatch($payload, $unknown, $transport) {
      |        $this->transport->send($payload);
      |        $this->metrics?->timing($payload);
      |        $this->ambiguous->record();
      |        $this->counter->record();
      |        $unknown->transport->send($payload);
      |        $this->$transport->send($payload);
      |    }
      |}
      |
      |class DerivedService extends Service {
      |    public function dispatchInherited($payload) {
      |        $this->transport->send($payload);
      |    }
      |}
      |
      |class Holder {
      |    public MetricsClient $transport;
      |}
      |
      |function dispatchThroughParameter(Holder $holder, $payload) {
      |    $holder->transport->timing($payload);
      |}
      |
      |class AssignedService {
      |    private $transport;
      |    private $metrics;
      |
      |    public function __construct(MetricsClient $metrics) {
      |        $this->transport = new MailClient();
      |        $this->metrics = $metrics;
      |    }
      |
      |    public function dispatchAssigned($payload) {
      |        $this->transport->send($payload);
      |        $this->metrics->timing($payload);
      |    }
      |}
      |""".stripMargin)

    "resolve declared, nullable and inherited property types using the receiver's class" in {
      inside(cpg.method.nameExact("dispatch").call.codeExact("$this->transport->send($payload)").l) { case List(call) =>
        call.methodFullName shouldBe "Vendor\\SendGrid.send"
        call.receiver.isCall.typeFullName.l shouldBe List("Vendor\\SendGrid")
        call.callee.fullName.l should contain("Vendor\\SendGrid.send")
      }
      cpg.method.nameExact("dispatch").call.nameExact("timing").methodFullName.l shouldBe
        List("Vendor\\DogStatsd.timing")
      cpg.method.nameExact("dispatchInherited").call.nameExact("send").methodFullName.l shouldBe
        List("Vendor\\SendGrid.send")
      cpg.method.nameExact("dispatchThroughParameter").call.nameExact("timing").methodFullName.l shouldBe
        List("Vendor\\DogStatsd.timing")
    }

    "resolve property types inferred from constructor assignments" in {
      cpg.method.nameExact("dispatchAssigned").call.nameExact("send").methodFullName.l shouldBe
        List("Vendor\\SendGrid.send")
      cpg.method.nameExact("dispatchAssigned").call.nameExact("timing").methodFullName.l shouldBe
        List("Vendor\\DogStatsd.timing")
    }

    "keep calls unresolved for ambiguous, non-object, and unknown receiver types" in {
      cpg.method.nameExact("dispatch").call.nameExact("record").methodFullName.l shouldBe
        List("<unresolvedNamespace>.record", "<unresolvedNamespace>.record")
      cpg.method
        .nameExact("dispatch")
        .call
        .codeExact("$unknown->transport->send($payload)", "$this->$transport->send($payload)")
        .methodFullName
        .l shouldBe List("<unresolvedNamespace>.send", "<unresolvedNamespace>.send")
    }
  }

  "identically named receivers in different scopes" should {
    lazy val cpg = code("""
      |<?php
      |class ConcreteClient {
      |    public function publish($payload) {}
      |}
      |
      |class TypedGateway {
      |    public ConcreteClient $transport;
      |
      |    public function forwardTyped($payload) {
      |        $this->transport->publish($payload);
      |    }
      |}
      |
      |class UntypedGateway {
      |    public $transport;
      |
      |    public function forwardUntyped($payload) {
      |        $this->transport->publish($payload);
      |    }
      |}
      |
      |function publish($payload) {}
      |publish(null);
      |
      |function throughTypedParameter(ConcreteClient $client, $payload) {
      |    $client->publish($payload);
      |}
      |
      |function throughUntypedParameter($client, $payload) {
      |    $client->publish($payload);
      |}
      |""".stripMargin)

    "link a typed receiver to its declared method without changing other scopes" in {
      val typed = cpg.method.nameExact("forwardTyped").call.nameExact("publish").head
      typed.methodFullName shouldBe "ConcreteClient.publish"
      typed.callee.isExternal(false).fullName.l shouldBe List("ConcreteClient.publish")

      cpg.method.nameExact("throughTypedParameter").call.nameExact("publish").methodFullName.l shouldBe
        List("ConcreteClient.publish")
      cpg.method
        .nameExact("forwardUntyped", "throughUntypedParameter")
        .call
        .nameExact("publish")
        .methodFullName
        .l shouldBe
        List("<unresolvedNamespace>.publish", "<unresolvedNamespace>.publish")
    }
  }

  "property reads and writes across scopes" should {
    lazy val cpg = code("""
      |<?php
      |class Client { public function send($payload) {} }
      |class OtherClient { public function send($payload) {} }
      |class Factory { public function client(): OtherClient { return new OtherClient(); } }
      |
      |class Base {
      |    private $transport;
      |    public function runBase($payload) { $this->transport->send($payload); }
      |}
      |class Child extends Base {
      |    private $transport;
      |    public function __construct() { $this->transport = new Client(); }
      |    public function runChild($payload) { $this->transport->send($payload); }
      |}
      |class DynamicWrite {
      |    public $transport;
      |    public function __construct($transport) { $this->$transport = new Client(); }
      |    public function runDynamic($payload) { $this->transport->send($payload); }
      |}
      |class MultipleWrites {
      |    public $transport;
      |    private Factory $factory;
      |    public function __construct() {
      |        $this->transport = new Client();
      |        $this->transport = $this->factory->client();
      |    }
      |    public function runAmbiguous($payload) { $this->transport->send($payload); }
      |    public function runAmbiguousThroughLocal($payload) {
      |        $client = $this->transport;
      |        $client->send($payload);
      |    }
      |    public function runChained($payload) { $this->factory->client()->send($payload); }
      |}
      |class Grandparent { protected Client|null $transport; }
      |class ParentClass extends Grandparent { protected ?Client $transport; }
      |class Derived extends ParentClass {
      |    public function runInherited($payload) { $this->transport?->send($payload); }
      |}
      |class NullableDerived extends Grandparent {
      |    public function runExplicitUnion($payload) { $this->transport?->send($payload); }
      |}
      |class Holder {
      |    public $transport;
      |    public function __construct() { $this->transport = new Client(); }
      |}
      |function runTemporary(Holder $holder, $payload) {
      |    $client = $holder->transport;
      |    $client->send($payload);
      |}
      |""".stripMargin)

    "keep assignments separate from shadowed private members and dynamic names" in {
      cpg.method.nameExact("runBase", "runDynamic").call.nameExact("send").methodFullName.l shouldBe
        List("<unresolvedNamespace>.send", "<unresolvedNamespace>.send")
      cpg.method.nameExact("runChild").call.nameExact("send").methodFullName.l shouldBe List("Client.send")
    }

    "retain ambiguous calls and use declared return types for chained calls" in {
      val member = cpg.typeDecl.nameExact("MultipleWrites").member.nameExact("transport").head
      (member.typeFullName +: member.dynamicTypeHintFullName).toSet should contain allOf ("Client", "OtherClient")
      cpg.method.nameExact("runAmbiguous", "runAmbiguousThroughLocal").call.nameExact("send").methodFullName.l shouldBe
        List("<unresolvedNamespace>.send", "<unresolvedNamespace>.send")
      cpg.method.nameExact("runChained").call.nameExact("send").callee.fullName.l shouldBe List("OtherClient.send")
    }

    "read the nearest inherited property and preserve property loads through local variables" in {
      cpg.method
        .nameExact("runInherited", "runExplicitUnion", "runTemporary")
        .call
        .nameExact("send")
        .methodFullName
        .l shouldBe
        List("Client.send", "Client.send", "Client.send")
    }
  }

  "property evidence across functions and files" should {
    lazy val cpg = code(
      """
      |<?php
      |namespace Clients;
      |class FirstClient { public function publish($payload) {} }
      |class SecondClient { public function publish($payload) {} }
      |class Holder {
      |    public $transport;
      |    public function direct($payload) { $this->transport->publish($payload); }
      |    public function throughAlias($payload) {
      |        $handle = $this->transport;
      |        $handle->publish($payload);
      |    }
      |}
      |function unrelated($holder, $payload) {
      |    $handle = $holder->transport;
      |    $handle->publish($payload);
      |}
      |class UnionHolder {
      |    public FirstClient|SecondClient $transport;
      |    public function throughUnionAlias($payload) {
      |        $handle = $this->transport;
      |        $handle->publish($payload);
      |    }
      |}
      |""".stripMargin,
      "holder.php"
    )
      .moreCode(
        """
      |<?php
      |namespace Clients;
      |function configureFirst(Holder $holder) { $holder->transport = new FirstClient(); }
      |function unrelatedInWriterFile($holder, $payload) {
      |    $handle = $holder->transport;
      |    $handle->publish($payload);
      |}
      |""".stripMargin,
        "first.php"
      )
      .moreCode(
        """
      |<?php
      |namespace Clients;
      |function configureSecond(Holder $holder) { $holder->transport = new SecondClient(); }
      |""".stripMargin,
        "second.php"
      )

    "aggregate writes across files before choosing either a direct or aliased call target" in {
      val member = cpg.typeDecl.nameExact("Holder").member.nameExact("transport").head
      member.dynamicTypeHintFullName.toSet shouldBe Set("Clients\\FirstClient", "Clients\\SecondClient")

      val calls = cpg.method.nameExact("direct", "throughAlias", "throughUnionAlias").call.nameExact("publish").l
      calls.map(_.methodFullName) shouldBe List.fill(3)("<unresolvedNamespace>.publish")
      calls.iterator.callee.isExternal(false).l shouldBe empty
    }

    "avoid borrowing a property value from an identically named parameter in another function" in {
      val calls = cpg.method.nameExact("unrelated", "unrelatedInWriterFile").call.nameExact("publish").l
      calls.map(_.methodFullName) shouldBe List("<unresolvedNamespace>.publish", "<unresolvedNamespace>.publish")
      calls.iterator.callee.isExternal(false).l shouldBe empty
    }
  }

  "property evidence through local aliases and return values" should {
    lazy val cpg = code("""
      |<?php
      |class SendGrid { public function send($payload) {} }
      |class OtherClient { public function send($payload) {} }
      |class Factory { public function make(): OtherClient { return new OtherClient(); } }
      |
      |class Sender {
      |    public $transport;
      |    private SendGrid $typed;
      |    public function writeField($transport, $payload) {
      |        $this->transport = new SendGrid();
      |        $transport->send($payload);
      |    }
      |    public function throughAlias($payload) {
      |        $local = $this->typed;
      |        $local->send($payload);
      |    }
      |}
      |class UntypedSender {
      |    public $transport;
      |    public function writeLocal(SendGrid $transport, $payload) {
      |        $transport = new SendGrid();
      |        $this->transport->send($payload);
      |        $local = $this->transport;
      |        $local->send($payload);
      |    }
      |}
      |class ReassignedSender {
      |    public $sender;
      |    public function __construct() {
      |        $this->sender = new SendGrid();
      |        $factory = new Factory();
      |        $this->sender = $factory->make();
      |    }
      |    public function forward($payload) {
      |        $this->sender->send($payload);
      |        $local = $this->sender;
      |        $local->send($payload);
      |    }
      |}
      |class FirstHolder { public $transport; }
      |class SecondHolder { public OtherClient $transport; }
      |function rebound($payload) {
      |    $holder = new FirstHolder();
      |    $holder->transport = new SendGrid();
      |    $holder = new SecondHolder();
      |    $local = $holder->transport;
      |    $local->send($payload);
      |}
      |""".stripMargin)

    "keep fields separate from equally named locals and from earlier objects" in {
      val calls = cpg.method.nameExact("writeField", "writeLocal", "rebound").call.nameExact("send").l
      calls.map(_.methodFullName) shouldBe List.fill(4)("<unresolvedNamespace>.send")
      calls.iterator.callee.isExternal(false).l shouldBe empty
    }

    "preserve factory return evidence without resolving an ambiguous call" in {
      val member = cpg.typeDecl.nameExact("ReassignedSender").member.nameExact("sender").head
      member.dynamicTypeHintFullName.toSet shouldBe Set("SendGrid", "OtherClient")
      cpg.method.nameExact("forward").call.nameExact("send").methodFullName.l shouldBe
        List("<unresolvedNamespace>.send", "<unresolvedNamespace>.send")
    }

    "link a call through a local alias to the actual internal method" in {
      val alias = cpg.method.nameExact("throughAlias").call.nameExact("send").head
      alias.methodFullName shouldBe "SendGrid.send"
      alias.callee.map(method => method.fullName -> method.isExternal).l shouldBe List("SendGrid.send" -> false)
    }
  }

  "derived property evidence across compilation units" should {
    "replace the previous inference when another file supplies an additional receiver type" in {
      val cpg = code(
        """
        |<?php
        |class FirstClient { public function choose(): FirstPayload { return new FirstPayload(); } }
        |class SecondClient { public function choose(): SecondPayload { return new SecondPayload(); } }
        |class FirstPayload { public function send() {} }
        |class SecondPayload { public function send() {} }
        |class Holder {
        |    public $transport;
        |    public $dest;
        |    public function run() { $this->dest->send(); }
        |}
        |""".stripMargin,
        "holder.php"
      )
        .moreCode(
          """
          |<?php
          |function assignFirst(Holder $holder) {
          |    $holder->transport = new FirstClient();
          |    $holder->dest = $holder->transport->choose();
          |}
          |""".stripMargin,
          "first.php"
        )
        .moreCode(
          """
          |<?php
          |function assignSecond(Holder $holder) { $holder->transport = secondClient(); }
          |function secondClient() {
          |    $result = new SecondClient();
          |    return $result;
          |}
          |""".stripMargin,
          "second.php"
        )

      val member = cpg.typeDecl.nameExact("Holder").member.nameExact("dest").head
      member.dynamicTypeHintFullName.toSet shouldBe Set("FirstPayload", "SecondPayload")
      val send = cpg.method.nameExact("run").call.nameExact("send").head
      send.methodFullName shouldBe "<unresolvedNamespace>.send"
      send.callee.isExternal(false).l shouldBe empty
    }
  }

  "calls on constructor-promoted properties" should {
    lazy val cpg = code("""
      |<?php
      |namespace App;
      |use Predis\Client as RedisClient;
      |use Vendor\Publisher;
      |
      |class Gateway {
      |    public function __construct(
      |        private readonly RedisClient $cache,
      |        readonly Publisher $publisher,
      |        Publisher $unpromoted
      |    ) {}
      |
      |    public function handle($payload) {
      |        $this->cache->get($payload);
      |        $this->publisher->publish($payload);
      |        $this->unpromoted->publish($payload);
      |    }
      |}
      |""".stripMargin)

    "resolve SDK calls through the promoted property types" in {
      cpg.call.codeExact("$this->cache->get($payload)").methodFullName.l shouldBe List("Predis\\Client.get")
      cpg.call.codeExact("$this->publisher->publish($payload)").methodFullName.l shouldBe List(
        "Vendor\\Publisher.publish"
      )
      cpg.call.codeExact("$this->unpromoted->publish($payload)").methodFullName.l shouldBe
        List("<unresolvedNamespace>.publish")
    }

    "create members and initialize them from the constructor arguments" in {
      val member    = cpg.typeDecl.nameExact("Gateway").member
      val modifiers = member.map(field => field.name -> field.modifier.modifierType.toSet).toMap
      modifiers shouldBe Map("cache" -> Set("PRIVATE", "READONLY"), "publisher" -> Set("PUBLIC", "READONLY"))
      cpg.method.nameExact("__construct").call.nameExact(Operators.assignment).code.l shouldBe
        List("$this->cache = $cache", "$this->publisher = $publisher")
    }
  }

  "dispatch through an inherited client method" should {
    lazy val cpg = code("""
      |<?php
      |class Client { public function send($payload) {} }
      |class IntermediateClient extends Client { public function send($payload) {} }
      |class InheritedClient extends IntermediateClient {}
      |class OverridingClient extends IntermediateClient { public function send($payload) {} }
      |class Gateway {
      |    private InheritedClient $transport;
      |    private OverridingClient $overriding;
      |    public function dispatch($payload) {
      |        $this->transport->send($payload);
      |        $local = $this->transport;
      |        $local->send($payload);
      |        $this->overriding->send($payload);
      |    }
      |}
      |""".stripMargin)

    "link property and local calls to the nearest declaration while retaining their receiver types" in {
      val calls = cpg.method.nameExact("dispatch").call.nameExact("send").l.map { call =>
        (
          call.methodFullName,
          call.receiver.isCall.typeFullName.l ++ call.receiver.isIdentifier.typeFullName.l,
          call.callee.map(callee => callee.fullName -> callee.isExternal).l
        )
      }
      val inherited  = ("IntermediateClient.send", List("InheritedClient"), List("IntermediateClient.send" -> false))
      val overriding = ("OverridingClient.send", List("OverridingClient"), List("OverridingClient.send" -> false))
      calls shouldBe List(inherited, inherited, overriding)
    }
  }

  "unknown values in assignments" should {
    lazy val cpg = code("""
      |<?php
      |class Client { public function send($payload) {} }
      |function choose($flag, $unknown) {
      |    $candidate = new Client();
      |    if ($flag) { $candidate = $unknown; }
      |    return $candidate;
      |}
      |class Gateway {
      |    private $fromReturn;
      |    private $fromIdentifier;
      |    private $fromProperty;
      |    private $untouched;
      |    private $source;
      |    private $delayed;
      |    private Client $bounded;
      |    public function __construct($flag, $unknown) {
      |        $this->fromReturn = choose($flag, $unknown);
      |        $this->fromIdentifier = new Client();
      |        $this->fromProperty = new Client();
      |        if ($flag) {
      |            $this->fromIdentifier = $unknown;
      |            $this->fromProperty = $this->untouched;
      |        }
      |        $this->source = new Client();
      |        $this->delayed = $this->source;
      |        $copy = $unknown;
      |        $this->bounded = $copy;
      |    }
      |    public function dispatch($flag, $payload) {
      |        $this->fromReturn->send($payload);
      |        $this->fromIdentifier->send($payload);
      |        $this->fromProperty->send($payload);
      |        $local = new Client();
      |        if ($flag) { $local = $this->untouched; }
      |        $local->send($payload);
      |        $this->delayed->send($payload);
      |        $this->bounded->send($payload);
      |    }
      |}
      |""".stripMargin)

    "retain an unknown identifier in the return type of a reassigned local" in {
      val result = cpg.method.nameExact("choose").methodReturn.head
      result.typeFullName shouldBe "ANY"
      result.dynamicTypeHintFullName.toSet shouldBe Set("Client", "mixed")
    }

    "retain uncertainty when untyped receivers are overwritten by unknown values" in {
      val calls = cpg.call
        .codeExact(
          "$this->fromReturn->send($payload)",
          "$this->fromIdentifier->send($payload)",
          "$this->fromProperty->send($payload)",
          "$local->send($payload)"
        )
        .l
      calls.map(_.methodFullName) shouldBe List.fill(4)("<unresolvedNamespace>.send")
      calls.iterator.callee.isExternal(false).l shouldBe empty
    }

    "retract temporary uncertainty and use declared property types" in {
      val calls = cpg.call.codeExact("$this->delayed->send($payload)", "$this->bounded->send($payload)").l
      calls.map(_.methodFullName) shouldBe List.fill(2)("Client.send")
      calls.iterator.callee.isExternal(false).fullName.l shouldBe List.fill(2)("Client.send")
    }
  }

  "unknown factory and property returns" should {
    lazy val cpg = code("""
      |<?php
      |class Client { public function send($payload) {} }
      |class KnownFactory { public function make(): Client { return new Client(); } }
      |class UnknownFactory { public function make($value) { return $value; } }
      |function choose($known, $value) {
      |    if ($known) { $client = new Client(); return $client; }
      |    return $value;
      |}
      |class Receiver {
      |    public function get($name) { return $this->$name; }
      |    public function send($payload) {}
      |}
      |class Gateway {
      |    private Receiver $receiver;
      |    private KnownFactory|UnknownFactory $factory;
      |    private $transport;
      |    private $delegated;
      |    public function __construct($known, $value) {
      |        $this->transport = choose($known, $value);
      |        $this->delegated = $this->pick($value);
      |    }
      |    public function pick($value) { return $this->factory->make($value); }
      |    public function dispatch($name, $payload) {
      |        $this->transport->send($payload);
      |        $local = $this->transport;
      |        $local->send($payload);
      |        $this->delegated->send($payload);
      |        $this->receiver->get($name)->send($payload);
      |    }
      |}
      |""".stripMargin)

    "keep unknown alternatives through direct and delegated factory returns" in {
      val sends        = cpg.method.nameExact("dispatch").call.nameExact("send").l
      val factorySends = sends.filterNot(_.code.contains("->get("))
      factorySends.map(_.methodFullName) shouldBe List.fill(3)("<unresolvedNamespace>.send")
      factorySends.iterator.callee.isExternal(false).l shouldBe empty
    }

    "leave calls through an unknown dynamic property return unresolved" in {
      cpg.method.fullNameExact("Receiver.get").methodReturn.typeFullName.l shouldBe List("ANY")
      inside(cpg.call.codeExact("$this->receiver->get($name)->send($payload)").l) { case List(call) =>
        call.methodFullName shouldBe "<unresolvedNamespace>.send"
        call.callee.isExternal(false).l shouldBe empty
      }
    }
  }

  "visibility of methods on typed receivers" should {
    lazy val cpg = code("""
      |<?php
      |class SendGrid { public function send($payload) {} }
      |class OtherClient { public function send($payload) {} }
      |class ProtectedFactory {
      |    protected function make(): SendGrid { return new SendGrid(); }
      |    public function __call($name, $arguments): OtherClient { return new OtherClient(); }
      |}
      |class ProtectedChild extends ProtectedFactory {
      |    private ProtectedChild $factory;
      |    public function dispatchInSubclass($payload) {
      |        $this->factory->make()->send($payload);
      |    }
      |}
      |class Gateway {
      |    private ProtectedChild $factory;
      |    public function dispatchOutsideFamily($payload) {
      |        $this->factory->make()->send($payload);
      |        $local = $this->factory;
      |        $local->make()->send($payload);
      |    }
      |}
      |class PrivateFactory {
      |    private function make(): SendGrid { return new SendGrid(); }
      |    public function dispatchInDeclaringClass(PrivateChild $factory, $payload) {
      |        $local = $factory->make();
      |        $local->send($payload);
      |    }
      |}
      |class PrivateChild extends PrivateFactory {
      |    public function make(): OtherClient { return new OtherClient(); }
      |}
      |""".stripMargin)

    "exclude an inherited protected method and its return type from calls in unrelated scopes" in {
      val calls = cpg.method.nameExact("dispatchOutsideFamily").call.nameExact("make", "send").l
      calls should have size 4
      calls.map(_.methodFullName) should contain noneOf ("ProtectedFactory.make", "SendGrid.send")
      calls.iterator.callee.fullName.l should contain noneOf ("ProtectedFactory.make", "SendGrid.send")
      calls.map(_.typeFullName) should not contain "SendGrid"
    }

    "link a protected method called from a subclass scope" in {
      val callees = cpg.method.nameExact("dispatchInSubclass").call.nameExact("make", "send").callee.fullName.l
      callees should contain theSameElementsAs List("ProtectedFactory.make", "SendGrid.send")
    }

    "link a private method from its declaring scope even if the receiver subclass declares the same name" in {
      val callees = cpg.method.nameExact("dispatchInDeclaringClass").call.nameExact("make", "send").callee.fullName.l
      callees should contain theSameElementsAs List("PrivateFactory.make", "SendGrid.send")
    }
  }

  "dispatch through superclasses, interfaces and traits" should {
    lazy val cpg = code("""
      |<?php
      |class Client { public function send($payload) {} }
      |class SendGrid extends Client { public function send($payload) {} }
      |class OtherClient extends SendGrid { public function send($payload) {} }
      |interface FactoryContract { public function make(): Client; }
      |class BaseFactory { public function make(): SendGrid { return new SendGrid(); } }
      |class DirectFactory extends BaseFactory implements FactoryContract {}
      |class IntermediateFactory extends BaseFactory {}
      |class IndirectFactory extends IntermediateFactory implements FactoryContract {}
      |trait MakesOtherClient { public function make(): OtherClient { return new OtherClient(); } }
      |class TraitFactory extends BaseFactory { use MakesOtherClient; }
      |class OverridingFactory extends BaseFactory {
      |    use MakesOtherClient;
      |    public function make(): SendGrid { return new SendGrid(); }
      |}
      |class Gateway {
      |    private DirectFactory $direct;
      |    private IndirectFactory $indirect;
      |    private TraitFactory $withTrait;
      |    private OverridingFactory $overriding;
      |    public function dispatchDirect($payload) { $this->direct->make()->send($payload); }
      |    public function dispatchIndirect($payload) { $this->indirect->make()->send($payload); }
      |    public function dispatchThroughTrait($payload) { $this->withTrait->make()->send($payload); }
      |    public function dispatchOverride($payload) { $this->overriding->make()->send($payload); }
      |}
      |""".stripMargin)

    "prefer a direct superclass implementation to an interface declaration" in {
      val callees = cpg.method.nameExact("dispatchDirect").call.nameExact("make", "send").callee.fullName.l
      callees should contain theSameElementsAs List("BaseFactory.make", "SendGrid.send")
    }

    "prefer a more distant superclass implementation to a direct interface declaration" in {
      val callees = cpg.method.nameExact("dispatchIndirect").call.nameExact("make", "send").callee.fullName.l
      callees should contain theSameElementsAs List("BaseFactory.make", "SendGrid.send")
    }

    "prefer a trait method to an inherited superclass method" in {
      val callees = cpg.method.nameExact("dispatchThroughTrait").call.nameExact("make", "send").callee.fullName.l
      callees should contain theSameElementsAs List("MakesOtherClient.make", "OtherClient.send")
    }

    "prefer a method declared on the receiver class to a trait method" in {
      val callees = cpg.method.nameExact("dispatchOverride").call.nameExact("make", "send").callee.fullName.l
      callees should contain theSameElementsAs List("OverridingFactory.make", "SendGrid.send")
    }
  }

  "type recovery" should {
    "process a class attribute with a constant argument" in {
      val cpg = code("""<?php
        |#[AttributeUsingConstant(PHP_VERSION)]
        |class Holder {
        |  public function __construct(public \SendGrid\Client $client) {}
        |  public function demo() { $this->client->send(); }
        |}
        |""".stripMargin).cpg
      cpg.call.nameExact("send").methodFullName.l shouldBe List("SendGrid\\Client.send")
    }
  }

  "array slots with the same name in different methods" should {
    "only carry a receiver type through accesses in their own method" in {
      val cpg = code("""<?php
        |class Client {
        |    public function send($payload): void {}
        |}
        |class Holder {
        |    public function __construct(public Client $client) {}
        |}
        |function seed(Holder $holder, $payload) {
        |    $map["consumer"] = $holder->client;
        |    $sdk = $map["consumer"];
        |    $sdk->send($payload);
        |}
        |function separate(array $map, $payload) {
        |    $sdk = $map["consumer"];
        |    $sdk->send($payload);
        |}
        |""".stripMargin).cpg

      cpg.method.nameExact("seed").call.nameExact("send").callee.fullName.l shouldBe List("Client.send")
      val separate = cpg.method.nameExact("separate").call.nameExact("send")
      separate.methodFullName.l shouldBe List("<unresolvedNamespace>.send")
      cpg.method.nameExact("separate").call.nameExact("send").callee.isExternal(false).l shouldBe empty
    }
  }

  "dispatch through adapted traits" should {
    lazy val cpg = code("""
      |<?php
      |class SendGrid { public function send($payload) {} }
      |class OtherClient { public function send($payload) {} }
      |trait Maker {
      |    public function make(): SendGrid { return new SendGrid(); }
      |    public function another(): SendGrid { return new SendGrid(); }
      |}
      |class MagicFactory {
      |    public function __call($name, $arguments): OtherClient { return new OtherClient(); }
      |}
      |class AdaptedFactory extends MagicFactory { use Maker { make as protected; } }
      |class PlainFactory extends MagicFactory { use Maker; }
      |class Gateway {
      |    private AdaptedFactory $adapted;
      |    private PlainFactory $plain;
      |    public function dispatchAdapted($payload) { $this->adapted->make()->send($payload); }
      |    public function dispatchPlain($payload) { $this->plain->make()->send($payload); }
      |    public function dispatchAnother($payload) { $this->adapted->another()->send($payload); }
      |}
      |""".stripMargin)

    "exclude the return type of a trait method made protected at the use site" in {
      val calls = cpg.method.nameExact("dispatchAdapted").call.nameExact("make", "send").l
      calls should have size 2
      calls.map(_.methodFullName) should contain noneOf ("Maker.make", "SendGrid.send")
      calls.iterator.callee.fullName.l should contain noneOf ("Maker.make", "SendGrid.send")
      calls.map(_.typeFullName) should not contain "SendGrid"
    }

    "resolve the same trait method on an unadapted class and unrelated methods on the adapted class" in {
      val unadapted  = cpg.method.nameExact("dispatchPlain").call.nameExact("make", "send").callee.fullName.l
      val unaffected = cpg.method.nameExact("dispatchAnother").call.nameExact("another", "send").callee.fullName.l
      unadapted should contain theSameElementsAs List("Maker.make", "SendGrid.send")
      unaffected should contain theSameElementsAs List("Maker.another", "SendGrid.send")
    }
  }

  "dynamic operations on typed properties" should {
    "leave the call without a guessed SDK method name" in {
      val cpg = code("""
        |<?php
        |class Gateway {
        |    private \SendGrid\Client $transport;
        |    public function dispatch($operation, $payload) { $this->transport->$operation($payload); }
        |}
        |""".stripMargin)
      inside(cpg.method.nameExact("dispatch").call.codeExact("$this->transport->$operation($payload)").l) {
        case List(call) =>
          call.methodFullName shouldBe "<unresolvedNamespace>.$operation"
          call.dynamicTypeHintFullName shouldBe empty
      }
    }
  }

  "shared lexical trait scope" should {
    "avoid assuming a trait method executes in the receiver's class" in {
      val cpg = code("""
        |<?php
        |class SendGrid { public function send($payload) {} }
        |class OtherClient { public function send($payload) {} }
        |trait Runner {
        |    public function dispatch(Factory $factory, $payload) { $factory->make()->send($payload); }
        |}
        |class Factory {
        |    use Runner;
        |    private function make(): SendGrid { return new SendGrid(); }
        |    public function __call($name, $arguments): OtherClient { return new OtherClient(); }
        |}
        |class ExternalRunner { use Runner; }
        |""".stripMargin)
      val calls = cpg.method.fullNameExact("Runner.dispatch").call.nameExact("make", "send").l
      calls should have size 2
      calls.map(_.methodFullName) should contain noneOf ("Factory.make", "SendGrid.send")
    }
  }
}
