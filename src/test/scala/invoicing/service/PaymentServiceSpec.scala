package invoicing.service

import cats.effect.*
import cats.syntax.all.*

import invoicing.{PostgresSuite, TestApp}
import invoicing.domain.*
import invoicing.external.PaymentRail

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
        assertEquals(moved, 1)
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
        assertEquals(moved, 0)
      }
    }
  }

  test("after a failed transfer the reason is stored and the invoice can be paid again") {
    val refusal = IO.raiseError[PaymentRail.Receipt](RuntimeException("x" * 2000))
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
        assertEquals(moved, 2)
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

}
