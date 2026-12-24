package invoicing.service

import cats.syntax.all.*

import invoicing.{PostgresSuite, TestApp}
import invoicing.db.{Page, PageSize}
import invoicing.domain.*

class InvoicingServiceSpec extends PostgresSuite {

  import InvoicingService.Error

  test("invoices issued at once get numbers without gaps, also after a failed insert") {
    withApp { app =>
      for {
        biller <- app.company("biller@example.com")
        payer  <- app.company("payer@example.com")
        failed <- app.invoices
                    .issue(biller.id)(_ => throw RuntimeException("no invoice"))
                    .attempt
        issued  <- List.fill(20)(app.issue(biller.id, payer.id)).parSequence
        numbers <- issued.traverse(TestApp.right).map(_.map(_.number.value).sorted)
      } yield {
        assert(failed.isLeft)
        assertEquals(numbers, (1 to 20).toList.map(n => f"INV-$n%06d"))
      }
    }
  }

  test("totals are the sums of the lines, and every line is stored") {
    withApp { app =>
      for {
        biller  <- app.company("biller@example.com")
        payer   <- app.company("payer@example.com")
        invoice <- app
                     .issue(biller.id, payer.id, lines = List.fill(2500)(TestApp.line))
                     .flatMap(TestApp.right)
        lines <- app.invoices.linesFor(invoice.id)
      } yield {
        assertEquals(lines.size, 2500)
        assertEquals(invoice.netMinor.value, 1500L * 2500)
        assertEquals(invoice.taxMinor.value, 285L * 2500)
        assertEquals(invoice.totalMinor.value, 1785L * 2500)
      }
    }
  }

  test("an amount too large to store is refused") {
    withApp { app =>
      val huge = TestApp.line.copy(quantity = LineQty.assume(BigDecimal("1e19")))
      for {
        biller <- app.company("biller@example.com")
        payer  <- app.company("payer@example.com")
        result <- app.issue(biller.id, payer.id, lines = List(huge))
      } yield assert(result == Left(Error.AmountOutOfRange), result)
    }
  }

  test("only the biller sends or cancels an invoice, and sends it once") {
    withApp { app =>
      for {
        biller  <- app.company("biller@example.com")
        payer   <- app.company("payer@example.com")
        draft   <- app.issue(biller.id, payer.id, InvoiceDeliveryMode.Manual).flatMap(TestApp.right)
        foreign <- app.invoicing.send(draft.id, payer.id)
        stolen  <- app.invoicing.cancel(draft.id, payer.id)
        sent    <- List.fill(10)(app.invoicing.send(draft.id, biller.id)).parSequence
        cancel  <- app.invoicing.cancel(draft.id, biller.id)
        again   <- app.invoicing.cancel(draft.id, biller.id)
      } yield {
        assert(foreign == Left(Error.NotFound), foreign)
        assert(stolen == Left(Error.NotFound), stolen)
        assertEquals(sent.count(_.isRight), 1)
        assertEquals(sent.count(_ == Left(Error.AlreadySent)), 9)
        assert(cancel == Right(()), cancel)
        assert(again == Left(Error.NotCancellable), again)
      }
    }
  }

  test("pages follow each other without losing or repeating an invoice") {
    withApp { app =>
      for {
        biller <- app.company("biller@example.com")
        payer  <- app.company("payer@example.com")
        issued <- List.fill(5)(app.issue(biller.id, payer.id).flatMap(TestApp.right)).sequence
        first  <- app.invoices.listForBiller(biller.id, Page(None, PageSize(3)))
        second <-
          app.invoices.listForBiller(biller.id, Page(first.lastOption.map(_.id), PageSize(3)))
        asPayer <- app.invoices.listForPayer(payer.id, Page.first)
      } yield {
        assertEquals(first.size, 3)
        assertEquals(
          (first ++ second).map(_.number.value),
          issued.map(_.number.value).reverse
        )
        assertEquals(asPayer.size, 5)
      }
    }
  }

}
