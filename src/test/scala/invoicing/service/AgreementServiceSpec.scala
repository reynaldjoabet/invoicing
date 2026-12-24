package invoicing.service

import java.time.LocalDate

import cats.effect.IO
import cats.syntax.all.*

import invoicing.{PostgresSuite, TestApp}
import invoicing.domain.*

class AgreementServiceSpec extends PostgresSuite {

  import AgreementService.Error

  private def draft(
      app: TestApp,
      biller: BusinessId,
      payer: BusinessId,
      services: List[ServiceId]
  ) =
    app.agreeing.draft(biller, payer, Title("Support"), Body("Terms"), CurrencyCode.EUR, services)

  test("an agreement is sent by its biller and signed by its payer, in that order") {
    withApp { app =>
      for {
        biller  <- app.company("biller@example.com")
        payer   <- app.company("payer@example.com")
        other   <- app.company("other@example.com")
        svc     <- app.service(biller.id)
        made    <- draft(app, biller.id, payer.id, List(svc.id)).flatMap(TestApp.right)
        early   <- app.agreeing.sign(made.id, payer.id)
        foreign <- app.agreeing.send(made.id, other.id)
        sent    <- app.agreeing.send(made.id, biller.id).flatMap(TestApp.right)
        self    <- app.agreeing.sign(made.id, biller.id)
        signed  <- app.agreeing.sign(made.id, payer.id).flatMap(TestApp.right)
        late    <- app.agreeing.reject(made.id, payer.id)
      } yield {
        assertEquals(made.serviceIds.map(_.value), List(svc.id.value))
        assert(early == Left(Error.WrongStatus), early)
        assert(foreign == Left(Error.NotFound), foreign)
        assert(sent.sentAt.isDefined)
        assert(self == Left(Error.WrongStatus), self)
        assert(signed.signedAt.isDefined)
        assert(late == Left(Error.WrongStatus), late)
      }
    }
  }

  test("another biller's service is refused and nothing is stored") {
    withApp { app =>
      for {
        biller <- app.company("biller@example.com")
        payer  <- app.company("payer@example.com")
        svc    <- app.service(payer.id)
        result <- draft(app, biller.id, payer.id, List(svc.id))
        stored <- app.agreements.listForBiller(biller.id, invoicing.db.Page.first)
      } yield {
        assert(result == Left(Error.UnknownService), result)
        assertEquals(stored.size, 0)
      }
    }
  }

  test("the recurring job invoices the services of every signed agreement") {
    withApp { app =>
      for {
        biller <- app.company("biller@example.com")
        payer  <- app.company("payer@example.com")
        svc    <- app.service(biller.id)
        _      <- List
               .fill(3)(draft(app, biller.id, payer.id, List(svc.id)))
               .parSequence
               .flatMap(
                 _.traverse_(made =>
                   for {
                     a <- TestApp.right(made)
                     _ <- app.agreeing.send(a.id, biller.id).flatMap(TestApp.right)
                     _ <- app.agreeing.sign(a.id, payer.id).flatMap(TestApp.right)
                   } yield ()
                 )
               )
        job = RecurringInvoiceJob.make[IO](
                app.agreements,
                app.services,
                app.invoicing,
                (_, _, _) => IO.pure(None)
              )
        summary <- job.runOnce(LocalDate.of(2026, 12, 1))
      } yield assertEquals(summary, RecurringInvoiceJob.Summary(generated = 3, skipped = 0))
    }
  }

}
