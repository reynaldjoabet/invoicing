package invoicing.service

import cats.effect.*
import cats.syntax.all.*

import invoicing.{PostgresSuite, TestApp}
import invoicing.domain.*
import invoicing.external.PaymentRail
import skunk.codec.all.text
import skunk.implicits.*

class PaymentServiceSpec extends PostgresSuite {

  import PaymentService.Error

  test("many payments of one invoice at once move the money once") {
    withApp { app =>
      for {
        biller  <- app.company("biller@example.com")
        payer   <- app.company("payer@example.com")
        invoice <- app.issue(biller.id, payer.id).flatMap(TestApp.right)
        results <- List
                     .fill(20)(app.paying.pay(invoice.id, payer.id, payer.accountId))
                     .parSequence
        moved  <- app.transfers.get
        stored <- app.invoices.find(invoice.id)
      } yield {
        assertEquals(results.count(_.isRight), 1)
        assertEquals(moved.size, 1)
        assertEquals(stored.map(_.status.toString), Some("Paid"))
        assert(
          results.flatMap(_.left.toOption).forall { e =>
            e == Error.PaymentInProgress || e == Error.NotPayable
          }
        )
      }
    }
  }

  test("another payer's invoice can't be paid") {
    withApp { app =>
      for {
        biller  <- app.company("biller@example.com")
        payer   <- app.company("payer@example.com")
        other   <- app.company("other@example.com")
        invoice <- app.issue(biller.id, payer.id).flatMap(TestApp.right)
        result  <- app.paying.pay(invoice.id, other.id, payer.accountId)
        moved   <- app.transfers.get
      } yield {
        assert(result == Left(Error.InvoiceNotFound), result)
        assertEquals(moved.size, 0)
      }
    }
  }

  test("after a refused transfer the reason is stored and the invoice can be paid again") {
    val refusal = IO.pure[TestApp.Answer](Left(PaymentRail.Refused("x" * 2000)))
    TestApp.make(refusal).use { app =>
      for {
        biller  <- app.company("biller@example.com")
        payer   <- app.company("payer@example.com")
        invoice <- app.issue(biller.id, payer.id).flatMap(TestApp.right)
        first   <- app.paying.pay(invoice.id, payer.id, payer.accountId)
        second  <- app.paying.pay(invoice.id, payer.id, payer.accountId)
        stored  <- app.payments.listFor(invoice.id, payer.id)
        others  <- app.payments.listFor(invoice.id, biller.id)
        moved   <- app.transfers.get
      } yield {
        assert(first == Left(Error.RailFailure), first)
        assert(second == Left(Error.RailFailure), second)
        assertEquals(moved.size, 2)
        assertEquals(stored.map(_.status.toString), List("Failed", "Failed"))
        assertEquals(stored.flatMap(_.failureReason).map(_.length), List(512, 512))
        assertEquals(others.size, 0)
      }
    }
  }

  test("an invoice can't be cancelled while its payment is under way") {
    val steps = (Deferred[IO, Unit], Deferred[IO, Unit]).tupled
    steps.flatMap { (started, finish) =>
      TestApp.make(started.complete(()) *> finish.get *> TestApp.captured).use { app =>
        for {
          biller    <- app.company("biller@example.com")
          payer     <- app.company("payer@example.com")
          invoice   <- app.issue(biller.id, payer.id).flatMap(TestApp.right)
          paying    <- app.paying.pay(invoice.id, payer.id, payer.accountId).start
          _         <- started.get
          cancelled <- app.invoicing.cancel(invoice.id, biller.id)
          _         <- finish.complete(())
          paid      <- paying.joinWithNever
        } yield {
          assert(cancelled == Left(InvoicingService.Error.NotCancellable), cancelled)
          assert(paid.isRight, paid)
        }
      }
    }
  }

  /**
    * An invoice whose first transfer moved the money, but whose answer got lost.
    */
  private def withLostAnswer(
      body: (TestApp, Invoice, TestApp.Company) => IO[Unit]
  ): IO[Unit] =
    Ref.of[IO, Boolean](true).flatMap { first =>
      val lostOnce = first.getAndSet(false).flatMap { lost =>
        if (lost) IO.raiseError(java.util.concurrent.TimeoutException("no answer"))
        else TestApp.captured
      }
      TestApp.make(lostOnce).use { app =>
        for {
          biller  <- app.company("biller@example.com")
          payer   <- app.company("payer@example.com")
          invoice <- app.issue(biller.id, payer.id).flatMap(TestApp.right)
          result  <- app.paying.pay(invoice.id, payer.id, payer.accountId)
          _        = assert(result == Left(Error.OutcomeUnknown), result)
          _       <- body(app, invoice, payer)
        } yield ()
      }
    }

  private def age(app: TestApp, by: String): IO[Unit] =
    app.pool
      .use(
        _.execute(
          sql"UPDATE payments SET initiated_at = initiated_at - $text::interval".command
        )(by)
      )
      .void

  test("a transfer without an answer is not repeated at once, and blocks cancelling") {
    withLostAnswer { (app, invoice, payer) =>
      for {
        retry     <- app.paying.pay(invoice.id, payer.id, payer.accountId)
        cancelled <- app.invoicing.cancel(invoice.id, invoice.billerId)
        stored    <- app.payments.listFor(invoice.id, payer.id)
        moved     <- app.transfers.get
      } yield {
        assert(retry == Left(Error.PaymentInProgress), retry)
        assert(cancelled == Left(InvoicingService.Error.NotCancellable), cancelled)
        assertEquals(moved.size, 1)
        assertEquals(stored.map(_.status.toString), List("Initiated"))
        assertEquals(
          stored.flatMap(_.failureReason),
          List("no answer from the rail: no answer")
        )
      }
    }
  }

  test("paying again later repeats the same transfer, also when asked many times at once") {
    withLostAnswer { (app, invoice, payer) =>
      for {
        _       <- age(app, "2 minutes")
        retries <- List
                     .fill(10)(app.paying.pay(invoice.id, payer.id, payer.accountId))
                     .parSequence
        stored <- app.payments.listFor(invoice.id, payer.id)
        paid   <- app.invoices.find(invoice.id)
        keys   <- app.transfers.get
      } yield {
        assert(retries.exists(_.isRight), retries)
        assert(retries.flatMap(_.left.toOption).forall(_ == Error.NotPayable), retries)
        assertEquals(keys.map(_.value).distinct, stored.map(_.id.value))
        assertEquals(stored.map(_.status.toString), List("Captured"))
        assertEquals(stored.flatMap(_.failureReason), Nil)
        assertEquals(paid.map(_.status.toString), Some("Paid"))
      }
    }
  }

  test("a transfer is never repeated once the rail may have forgotten its key") {
    withLostAnswer { (app, invoice, payer) =>
      for {
        _     <- age(app, "23 hours")
        retry <- app.paying.pay(invoice.id, payer.id, payer.accountId)
        moved <- app.transfers.get
      } yield {
        assert(retry == Left(Error.PaymentInProgress), retry)
        assertEquals(moved.size, 1)
      }
    }
  }

  test("an open payment from another account is not replaced") {
    withLostAnswer { (app, invoice, payer) =>
      for {
        _      <- age(app, "2 minutes")
        first  <- app.bankAccounts.find(payer.accountId)
        second <- first.traverse(a =>
                    app.bankAccounts.add(
                      a.copy(id = BankAccountId.assume(UuidGen.next()), isDefault = false)
                    )
                  )
        retry <- second.traverse(a => app.paying.pay(invoice.id, payer.id, a.id))
        moved <- app.transfers.get
      } yield {
        assert(retry == Some(Left(Error.PaymentInProgress)), retry)
        assertEquals(moved.size, 1)
      }
    }
  }

}
