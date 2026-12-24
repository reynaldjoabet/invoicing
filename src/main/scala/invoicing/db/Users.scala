package invoicing.db

import cats.effect.*

import invoicing.domain.*
import skunk.*
import skunk.implicits.*

trait Users[F[_]] {

  /**
    * None when the email address is already in use.
    */
  def create(u: User): F[Option[User]]

  def find(id: UserId): F[Option[User]]
  def findByEmail(email: Email): F[Option[User]]

}

object Users {

  import Codecs.{email as emailC, user as userC, userId as userIdC}

  def make[F[_]: Concurrent](pool: Resource[F, Session[F]]): Users[F] = new Users[F] {
    def create(u: User): F[Option[User]]       = pool.use(_.option(Q.insert)(u))
    def find(id: UserId): F[Option[User]]      = pool.use(_.option(Q.byId)(id))
    def findByEmail(e: Email): F[Option[User]] = pool.use(_.option(Q.byEmail)(e))
  }

  private object Q {

    val insert: Query[User, User] =
      sql"""INSERT INTO users (id, email, password_hash, full_name, created_at)
            VALUES ${userC.values}
            ON CONFLICT (email) DO NOTHING
            RETURNING id, email, password_hash, full_name, created_at""".query(userC)

    val byId: Query[UserId, User] =
      sql"""SELECT id, email, password_hash, full_name, created_at
            FROM users WHERE id = $userIdC""".query(userC)

    val byEmail: Query[Email, User] =
      sql"""SELECT id, email, password_hash, full_name, created_at
            FROM users WHERE email = $emailC""".query(userC)

  }

}
