package invoicing.http

import cats.effect.IO
import cats.syntax.all.*

import invoicing.{PostgresSuite, TestApp}
import invoicing.domain.*
import org.http4s.*
import org.typelevel.ci.CIString

class RoutesSpec extends PostgresSuite {

  private def call(
      app: TestApp,
      method: Method,
      path: String,
      user: UserId,
      business: Option[BusinessId],
      body: String = ""
  ): IO[Int] =
    app.http
      .run(
        Request[IO](method, Uri.unsafeFromString(path))
          .withEntity(body)
          .withHeaders(
            Header.Raw(CIString("X-User-Id"), user.value.toString) ::
              Header.Raw(CIString("Content-Type"), "application/json") ::
              business.map(b => Header.Raw(CIString("X-Business-Id"), b.value.toString)).toList
          )
      )
      // What the server does with a body it can't read.
      .recover { case failure: MessageFailure => failure.toHttpResponse(HttpVersion.`HTTP/1.1`) }
      .map(_.status.code)

  test("an invited user has no access before accepting, and only they can accept") {
    withApp { app =>
      for {
        company <- app.company("owner@example.com")
        guest   <- app.user("guest@example.com")
        invited <- app.onboarding
                     .inviteMember(company.id, guest.email, BusinessRole.Member)
                     .flatMap(TestApp.right)
        accept   = s"/memberships/${invited.id.value}/accept"
        list     = "/biller/invoices"
        before  <- call(app, Method.GET, list, guest.id, Some(company.id))
        byOther <- call(app, Method.POST, accept, company.owner.id, None)
        byGuest <- call(app, Method.POST, accept, guest.id, None)
        after   <- call(app, Method.GET, list, guest.id, Some(company.id))
      } yield assertEquals((before, byOther, byGuest, after), (403, 404, 204, 200))
    }
  }

  test("a business in the path must be the one the user acts for") {
    withApp { app =>
      for {
        mine   <- app.company("mine@example.com")
        theirs <- app.company("theirs@example.com")
        path    = s"/businesses/${theirs.id.value}/members"
        body    = """{"email":"mine@example.com","role":"owner"}"""
        status <- call(app, Method.POST, path, mine.owner.id, Some(mine.id), body)
      } yield assertEquals(status, 403)
    }
  }

  test("lists take a limit and a cursor, and refuse malformed ones") {
    withApp { app =>
      for {
        mine     <- app.company("mine@example.com")
        statuses <-
          List("?limit=2", "?limit=0", "?limit=201", "?limit=x", "?before=x").traverse(q =>
            call(app, Method.GET, s"/biller/invoices$q", mine.owner.id, Some(mine.id))
          )
      } yield assertEquals(statuses, List(200, 400, 400, 400, 400))
    }
  }

  test("two signups with one address at once: one gets it") {
    withApp { app =>
      for {
        results <- List
                     .fill(4)(
                       app.auth.signup(Email("new@example.com"), "passw0rd1", FullName("New User"))
                     )
                     .parSequence
      } yield assertEquals(results.count(_.isRight), 1)
    }
  }

  test("a line quantity must be positive") {
    withApp { app =>
      for {
        mine  <- app.company("mine@example.com")
        payer <- app.company("payer@example.com")
        body   = s"""{"payerId":"${payer.id.value}","currency":"EUR","issuedOn":"2026-12-01",
                    "dueOn":"2026-12-15","deliveryMode":"manual","lines":[{"description":"x",
                    "quantity":-5,"unitPriceMinor":100,"taxBps":0}]}"""
        status <- call(app, Method.POST, "/biller/invoices", mine.owner.id, Some(mine.id), body)
      } yield assertEquals(status, 422)
    }
  }

}
