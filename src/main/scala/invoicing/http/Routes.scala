package invoicing.http

import java.util.UUID

import cats.effect.*
import cats.syntax.all.*

import invoicing.db.*
import invoicing.domain.*
import invoicing.service.*
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.Http4sDsl
import org.typelevel.ci.*

// http4s matches requests on Method and Uri.Path. They are library types we cannot annotate
// with `derives CanEqual`, so strictEquality needs them opted in explicitly.
private given CanEqual[Method, Method]     = CanEqual.derived
private given CanEqual[Uri.Path, Uri.Path] = CanEqual.derived

/**
  * Single routing surface for biller + payer + admin.
  *
  * Header conventions:
  *   - `X-User-Id` is the authenticated principal (set by an upstream JWT validator in production).
  *   - `X-Business-Id` identifies which Business the user is acting *as*. The same user can act as
  *     biller in one request and payer in the next — the "mode switch" the brief describes is just
  *     changing this header.
  *
  * Each route that touches business data verifies the principal has a membership in the asserted
  * business.
  */
final class Routes[F[_]: Concurrent: Clock](
    auth: Auth[F],
    users: Users[F],
    businesses: Businesses[F],
    bankAccounts: BankAccounts[F],
    services: Services[F],
    agreements: Agreements[F],
    invoices: Invoices[F],
    payments: Payments[F],
    onboarding: Onboarding[F],
    invoicingSvc: InvoicingService[F],
    paymentSvc: PaymentService[F],
    agreementSvc: AgreementService[F]
) extends Http4sDsl[F] {

  import Json.given

  // ----- principals -----

  private def userOf(req: Request[F]): Option[UserId] =
    uuidHeader(req, ci"X-User-Id").map(UserId.assume)

  private def uuidHeader(req: Request[F], name: CIString): Option[UUID] =
    req.headers.get(name).flatMap(values => uuidVar(values.head.value, identity))

  /**
    * Returns Right if the principal is an accepted member of the asserted business.
    */
  private def authBusiness(req: Request[F]): F[Either[Response[F], (UserId, BusinessId)]] =
    (userOf(req), uuidHeader(req, ci"X-Business-Id").map(BusinessId.assume)).tupled match {
      case None         => Forbidden().map(Left(_))
      case Some((u, b)) =>
        businesses.isMember(u, b).flatMap {
          case true  => Concurrent[F].pure(Right((u, b)))
          case false => Forbidden().map(Left(_))
        }
    }

  /**
    * The same for a route with a business in its path, which must be the asserted one.
    */
  private def authBusiness(
      req: Request[F],
      path: BusinessId
  ): F[Either[Response[F], (UserId, BusinessId)]] =
    authBusiness(req).flatMap {
      case Right((_, bid)) if bid != path => Forbidden().map(Left(_))
      case other                          => Concurrent[F].pure(other)
    }

  // ----- paging -----

  /**
    * Reads `limit` (1 to 200) and `before` (the last id of the previous page). None when one of
    * them is there but malformed.
    */
  private def pageOf[Id](req: Request[F], toId: UUID => Id): Option[Page[Id]] = {
    val params = req.uri.query.params
    val size   = params.get("limit") match {
      case None    => Some(PageSize.Default)
      case Some(n) => n.toIntOption.flatMap(PageSize.option(_))
    }
    val before = params.get("before") match {
      case None    => Some(None)
      case Some(b) => uuidVar(b, toId).map(Some(_))
    }
    (before, size).mapN(Page(_, _))
  }

  // ----- errors -----

  private def errorBody(error: Any): io.circe.Json = Map("error" -> error.toString).asJson

  private def refused(error: InvoicingService.Error): F[Response[F]] = {
    import InvoicingService.Error
    error match {
      case Error.NotFound                           => NotFound(errorBody(error))
      case Error.AlreadySent | Error.NotCancellable => Conflict(errorBody(error))
      case Error.BillerNotFound | Error.PayerNotFound | Error.KybNotApproved | Error.NoLines |
          Error.InvalidDueDate | Error.AmountOutOfRange =>
        BadRequest(errorBody(error))
    }
  }

  private def refused(error: AgreementService.Error): F[Response[F]] = {
    import AgreementService.Error
    error match {
      case Error.NotFound       => NotFound(errorBody(error))
      case Error.WrongStatus    => Conflict(errorBody(error))
      case Error.UnknownService => BadRequest(errorBody(error))
    }
  }

  private def refused(error: PaymentService.Error): F[Response[F]] = {
    import PaymentService.Error.*
    error match {
      case InvoiceNotFound                                                                    => NotFound(errorBody(error))
      case NotPayable | PaymentInProgress                                                     => Conflict(errorBody(error))
      case RailFailure                                                                        => BadGateway(errorBody(error))
      case OutcomeUnknown                                                                     => GatewayTimeout(errorBody(error))
      case BankAccountNotFound | BankAccountMismatch | BillerNotApproved | BillerHasNoAccount =>
        BadRequest(errorBody(error))
    }
  }

  private def refused(error: Onboarding.Error): F[Response[F]] = {
    import Onboarding.Error.*
    error match {
      case InviteeNotFound | InvitationNotFound => NotFound(errorBody(error))
      case NeedVatOrEin                         => BadRequest(errorBody(error))
    }
  }

  // ----- path vars -----

  private object BizVar {
    def unapply(s: String): Option[BusinessId] = uuidVar(s, BusinessId.assume)
  }
  private object MemVar {
    def unapply(s: String): Option[MembershipId] = uuidVar(s, MembershipId.assume)
  }
  private object ServiceVar {
    def unapply(s: String): Option[ServiceId] = uuidVar(s, ServiceId.assume)
  }
  private object AgreementVar {
    def unapply(s: String): Option[AgreementId] = uuidVar(s, AgreementId.assume)
  }
  private object InvoiceVar {
    def unapply(s: String): Option[InvoiceId] = uuidVar(s, InvoiceId.assume)
  }
  // private object BankAcctVar { def unapply(s: String): Option[BankAccountId] = uuidVar(s, BankAccountId.assume) }

  private def uuidVar[A](s: String, f: UUID => A): Option[A] =
    scala.util.Try(UUID.fromString(s)).toOption.map(f)

  val routes: HttpRoutes[F] = HttpRoutes.of[F] {

    case GET -> Root / "health" =>
      Ok(Map("status" -> "ok").asJson)

    // ----- auth -----

    case req @ POST -> Root / "auth" / "signup" =>
      req.as[Json.SignupBody].flatMap { b =>
        auth.signup(b.email, b.password, b.fullName).flatMap {
          case Right(u)                         => Created(u)
          case Left(Auth.Error.EmailTaken)      => Conflict(Map("error" -> "email_taken").asJson)
          case Left(Auth.Error.PasswordTooWeak) =>
            BadRequest(Map("error" -> "password_too_weak").asJson)
          case Left(Auth.Error.InvalidCredentials) =>
            Forbidden(Map("error" -> "invalid").asJson)
        }
      }

    case req @ POST -> Root / "auth" / "login" =>
      req
        .as[Json.LoginBody]
        .flatMap(b =>
          auth.login(b.email, b.password).flatMap {
            case Right(u) => Ok(u)
            case Left(_)  => Forbidden(Map("error" -> "invalid").asJson)
          }
        )

    // ----- onboarding: businesses, KYB, members -----

    case req @ POST -> Root / "businesses" =>
      userOf(req) match {
        case None      => Forbidden()
        case Some(uid) =>
          req
            .as[Json.CreateBusinessBody]
            .flatMap(b =>
              onboarding
                .createBusiness(uid, b.name, b.country, b.vat, b.ein, b.defaultCurrency)
                .flatMap {
                  case Right(biz) => Created(biz)
                  case Left(err)  => refused(err)
                }
            )
      }

    case req @ POST -> Root / "businesses" / BizVar(bid) / "kyb" =>
      authBusiness(req, bid).flatMap {
        case Left(r)  => Concurrent[F].pure(r)
        case Right(_) =>
          onboarding
            .submitKyb(bid)
            .flatMap(s => Accepted(Map("status" -> s.toString.toLowerCase).asJson))
      }

    case req @ POST -> Root / "businesses" / BizVar(bid) / "members" =>
      authBusiness(req, bid).flatMap {
        case Left(r)  => Concurrent[F].pure(r)
        case Right(_) =>
          req
            .as[Json.InviteMemberBody]
            .flatMap(b =>
              onboarding
                .inviteMember(bid, b.email, b.role)
                .flatMap(_.fold(refused(_), Created(_)))
            )
      }

    // Only the user: the invitee isn't a member of the business yet.
    case req @ POST -> Root / "memberships" / MemVar(mid) / "accept" =>
      userOf(req) match {
        case None      => Forbidden()
        case Some(uid) =>
          onboarding.acceptInvitation(mid, uid).flatMap(_.fold(refused(_), _ => NoContent()))
      }

    // ----- bank accounts -----

    case req @ POST -> Root / "bank-accounts" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) =>
          req.as[Json.CreateBankAccountBody].flatMap { b =>
            for {
              now <- Clock[F].realTimeInstant
              a    = BankAccount(
                    BankAccountId.assume(UuidGen.next()),
                    bid,
                    b.accountType,
                    b.holderName,
                    b.iban,
                    b.bic,
                    b.routingNumber,
                    b.accountNumber,
                    b.currency,
                    b.isDefault,
                    now
                  )
              s <- bankAccounts.add(a)
              r <- Created(s)
            } yield r
          }
      }

    case req @ GET -> Root / "bank-accounts" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) => bankAccounts.listFor(bid).flatMap(Ok(_))
      }

    // ----- biller: services -----

    case req @ POST -> Root / "biller" / "services" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) =>
          req.as[Json.CreateServiceBody].flatMap { b =>
            for {
              now <- Clock[F].realTimeInstant
              s    = Service(
                    ServiceId.assume(UuidGen.next()),
                    bid,
                    b.title,
                    b.description,
                    b.kind,
                    b.interval,
                    b.unitPriceMinor,
                    b.currency,
                    b.taxBps,
                    false,
                    now
                  )
              saved <- services.create(s)
              r     <- Created(saved)
            } yield r
          }
      }

    case req @ GET -> Root / "biller" / "services" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) => services.listFor(bid, includeArchived = false).flatMap(Ok(_))
      }

    case req @ POST -> Root / "biller" / "services" / ServiceVar(sid) / "archive" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) =>
          services.archive(sid, bid).flatMap(done => if (done) NoContent() else NotFound())
      }

    // ----- biller: agreements -----

    case req @ POST -> Root / "biller" / "agreements" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) =>
          req
            .as[Json.CreateAgreementBody]
            .flatMap(b =>
              agreementSvc
                .draft(bid, b.payerId, b.title, b.body, b.currency, b.serviceIds)
                .flatMap(_.fold(refused(_), Created(_)))
            )
      }

    case req @ POST -> Root / "biller" / "agreements" / AgreementVar(aid) / "send" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) =>
          agreementSvc.send(aid, bid).flatMap(_.fold(refused(_), _ => Accepted()))
      }

    case req @ GET -> Root / "biller" / "agreements" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) =>
          pageOf(req, AgreementId.assume)
            .fold(BadRequest())(page => agreements.listForBiller(bid, page).flatMap(Ok(_)))
      }

    // ----- biller: invoices -----

    case req @ POST -> Root / "biller" / "invoices" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) =>
          req.as[Json.IssueInvoiceBody].flatMap { b =>
            val lineInputs = b.lines
              .map(l =>
                InvoicingService
                  .LineInput(l.serviceId, l.description, l.quantity, l.unitPriceMinor, l.taxBps)
              )
            invoicingSvc
              .issue(
                bid,
                b.payerId,
                b.agreementId,
                b.currency,
                lineInputs,
                b.issuedOn,
                b.dueOn,
                b.deliveryMode,
                b.notes
              )
              .flatMap(_.fold(refused(_), Created(_)))
          }
      }

    case req @ POST -> Root / "biller" / "invoices" / InvoiceVar(iid) / "send" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) =>
          invoicingSvc.send(iid, bid).flatMap(_.fold(refused(_), Ok(_)))
      }

    case req @ POST -> Root / "biller" / "invoices" / InvoiceVar(iid) / "cancel" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) =>
          invoicingSvc.cancel(iid, bid).flatMap(_.fold(refused(_), _ => NoContent()))
      }

    case req @ GET -> Root / "biller" / "invoices" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) =>
          pageOf(req, InvoiceId.assume)
            .fold(BadRequest())(page => invoices.listForBiller(bid, page).flatMap(Ok(_)))
      }

    // ----- payer: incoming -----

    case req @ GET -> Root / "payer" / "agreements" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) =>
          pageOf(req, AgreementId.assume)
            .fold(BadRequest())(page => agreements.listForPayer(bid, page).flatMap(Ok(_)))
      }

    case req @ POST -> Root / "payer" / "agreements" / AgreementVar(aid) / "sign" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) =>
          agreementSvc.sign(aid, bid).flatMap(_.fold(refused(_), _ => NoContent()))
      }

    case req @ POST -> Root / "payer" / "agreements" / AgreementVar(aid) / "reject" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) =>
          agreementSvc.reject(aid, bid).flatMap(_.fold(refused(_), _ => NoContent()))
      }

    case req @ GET -> Root / "payer" / "invoices" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) =>
          pageOf(req, InvoiceId.assume)
            .fold(BadRequest())(page => invoices.listForPayer(bid, page).flatMap(Ok(_)))
      }

    case req @ POST -> Root / "payer" / "invoices" / InvoiceVar(iid) / "pay" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) =>
          req
            .as[Json.PayInvoiceBody]
            .flatMap(b =>
              paymentSvc.pay(iid, bid, b.bankAccountId).flatMap(_.fold(refused(_), Created(_)))
            )
      }

    case req @ GET -> Root / "payer" / "invoices" / InvoiceVar(iid) / "payments" =>
      authBusiness(req).flatMap {
        case Left(r)         => Concurrent[F].pure(r)
        case Right((_, bid)) => payments.listFor(iid, bid).flatMap(Ok(_))
      }

    // ----- admin: simple user search -----

    case GET -> Root / "admin" / "users" / userSeg =>
      uuidVar(userSeg, UserId.assume) match {
        case None      => BadRequest()
        case Some(uid) => users.find(uid).flatMap(_.fold(NotFound())(u => Ok(u)))
      }
  }

}
