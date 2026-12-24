package invoicing.service

import cats.effect.*
import cats.syntax.all.*

import invoicing.db.*
import invoicing.domain.*
import invoicing.external.Notifications

trait AgreementService[F[_]] {

  def draft(
      billerId: BusinessId,
      payerId: BusinessId,
      title: Title,
      body: Body,
      currency: CurrencyCode,
      services: List[ServiceId]
  ): F[Either[AgreementService.Error, Agreement]]

  /**
    * The biller sends its own draft to the payer.
    */
  def send(id: AgreementId, billerId: BusinessId): F[Either[AgreementService.Error, Agreement]]

  def sign(id: AgreementId, payerId: BusinessId): F[Either[AgreementService.Error, Agreement]]
  def reject(id: AgreementId, payerId: BusinessId): F[Either[AgreementService.Error, Agreement]]

  /**
    * Either side may end a signed agreement.
    */
  def terminate(id: AgreementId, partyId: BusinessId): F[Either[AgreementService.Error, Agreement]]

  def remind(id: AgreementId): F[Unit]

}

object AgreementService {

  enum Error derives CanEqual {

    /**
      * A service of the draft doesn't exist or belongs to another biller.
      */
    case UnknownService

    /**
      * There is no such agreement, or it isn't this business's to change.
      */
    case NotFound

    /**
      * The agreement's status doesn't allow the change, such as signing one that wasn't sent.
      */
    case WrongStatus

  }

  def make[F[_]: Sync](
      agreements: Agreements[F],
      notifications: Notifications[F],
      contactFor: BusinessId => F[Option[Email]]
  ): AgreementService[F] = new AgreementService[F] {

    def draft(
        billerId: BusinessId,
        payerId: BusinessId,
        title: Title,
        body: Body,
        currency: CurrencyCode,
        services: List[ServiceId]
    ): F[Either[Error, Agreement]] =
      for {
        now <- Clock[F].realTimeInstant
        a    = Agreement(
              id = AgreementId.assume(UuidGen.next()),
              billerId = billerId,
              payerId = payerId,
              title = title,
              body = body,
              currency = currency,
              status = AgreementStatus.Draft,
              serviceIds = services,
              sentAt = None,
              signedAt = None,
              terminatedAt = None,
              createdAt = now
            )
        saved <- agreements.create(a)
      } yield saved.toRight(Error.UnknownService)

    def send(id: AgreementId, billerId: BusinessId): F[Either[Error, Agreement]] =
      Clock[F].realTimeInstant
        .flatMap(agreements.markSent(id, billerId, _))
        .flatTap(_.traverse_(notifyPayer))
        .map(_.leftMap(toError))

    def sign(id: AgreementId, payerId: BusinessId): F[Either[Error, Agreement]] =
      Clock[F].realTimeInstant
        .flatMap(agreements.markSigned(id, payerId, _))
        .map(_.leftMap(toError))

    def reject(id: AgreementId, payerId: BusinessId): F[Either[Error, Agreement]] =
      agreements.markRejected(id, payerId).map(_.leftMap(toError))

    def terminate(id: AgreementId, partyId: BusinessId): F[Either[Error, Agreement]] =
      Clock[F].realTimeInstant
        .flatMap(agreements.markTerminated(id, partyId, _))
        .map(_.leftMap(toError))

    def remind(id: AgreementId): F[Unit] =
      agreements.find(id).flatMap(_.traverse_(notifyPayer))

    private def notifyPayer(a: Agreement): F[Unit] =
      contactFor(a.payerId).flatMap(_.traverse_(notifications.emailAgreementSent(_, a)))
  }

  private def toError(refused: Agreements.ChangeRefused): Error = refused match {
    case Agreements.ChangeRefused.NotFound    => Error.NotFound
    case Agreements.ChangeRefused.WrongStatus => Error.WrongStatus
  }

}
