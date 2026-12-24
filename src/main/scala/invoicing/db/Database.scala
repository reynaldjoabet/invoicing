package invoicing.db

import cats.effect.*
import cats.effect.std.Console
import fs2.io.net.Network

import invoicing.config.DbConfig
import org.typelevel.otel4s.metrics.MeterProvider
import org.typelevel.otel4s.trace.TracerProvider
import skunk.Session

object Database {

  /**
    * A statement that waits for a lock, a slow query and a forgotten open transaction all end by
    * themselves, so that none of them can hold a connection or a row lock for long.
    */
  private val timeouts: Map[String, String] = Map(
    "lock_timeout"                        -> "5s",
    "statement_timeout"                   -> "30s",
    "idle_in_transaction_session_timeout" -> "30s"
  )

  def pool[F[_]: {Temporal, TracerProvider, MeterProvider, Network, Console}](
      config: DbConfig
  ): Resource[F, Resource[F, Session[F]]] = {
    val builder = Session
      .Builder[F]
      .withHost(config.host)
      .withPort(config.port)
      .withDatabase(config.database)
      .withConnectionParameters(Session.DefaultConnectionParameters ++ timeouts)
    config.password
      .fold(builder.withUser(config.user))(builder.withUserAndPassword(config.user, _))
      .pooled(config.poolMax)
  }

}
