package invoicing.service

import cats.effect.*
import cats.syntax.all.*

import invoicing.db.Users
import invoicing.domain.*
import com.password4j.Password

trait Auth[F[_]] {

  def signup(email: Email, password: String, fullName: FullName): F[Either[Auth.Error, User]]
  def login(email: Email, password: String): F[Either[Auth.Error, User]]

}

object Auth {

  enum Error derives CanEqual {
    case EmailTaken, InvalidCredentials, PasswordTooWeak
  }

  def make[F[_]: Sync](users: Users[F]): Auth[F] = new Auth[F] {

    def signup(email: Email, password: String, fullName: FullName): F[Either[Error, User]] =
      validatePassword(password) match {
        case Left(err) => Sync[F].pure(Left(err))
        case Right(_)  =>
          users.findByEmail(email).flatMap {
            case Some(_) => Sync[F].pure(Left(Error.EmailTaken))
            case None    =>
              for {
                hash <- Sync[F].delay(Password.hash(password).withBcrypt().getResult)
                now  <- Clock[F].realTimeInstant
                u     = User(
                      UserId.assume(UuidGen.next()),
                      email,
                      PasswordHash.assume(hash),
                      fullName,
                      now
                    )
                saved <- users.create(u)
                // None: another signup took the address since the check above.
              } yield saved.toRight(Error.EmailTaken)
          }
      }

    def login(email: Email, password: String): F[Either[Error, User]] =
      users.findByEmail(email).map {
        case Some(u) if Password.check(password, u.passwordHash.value).withBcrypt() => Right(u)
        case _                                                                      => Left(Error.InvalidCredentials)
      }
  }

  private def validatePassword(p: String): Either[Error, Unit] =
    if (p.length < 8 || !p.exists(_.isDigit) || !p.exists(_.isLetter)) Left(Error.PasswordTooWeak)
    else Right(())

}
