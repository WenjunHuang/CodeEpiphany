package com.wenjunhuang.codeepiphany.services.http

import cats.effect.{ IO, Ref }
import java.net.HttpCookie
import org.typelevel.ci.CIString

import com.wenjunhuang.codeepiphany.model.CodeDojo

/** Seam for host-scoped HTTP cookie storage decoupled from IntelliJ persistence globals. */
trait CookieStore {
  def updateCookiesForHost(host: CIString, cookies: List[HttpCookie]): IO[Unit]

  def getCookiesForHost(host: CIString): IO[List[HttpCookie]]

  def findCookieForHost(host: CIString, cookieName: CIString): IO[Option[HttpCookie]] =
    getCookiesForHost(host).map(_.find(cookie => CIString(cookie.getName) == cookieName))

  def clearCookiesForHost(host: CIString): IO[Unit]
}

object CookieStore {
  private val allHostsKey: CIString => Option[CIString] =
    host => Some(CodeDojo.fromCIHostname(host).map(_.domain).getOrElse(host))

  private val dojoOnlyKey: CIString => Option[CIString] =
    host => CodeDojo.fromCIHostname(host).map(_.domain)

  private final class InMemoryCookieStore(
    ref: Ref[IO, Map[CIString, Map[CIString, HttpCookie]]],
    normalizeHost: CIString => Option[CIString]
  ) extends CookieStore {
    override def updateCookiesForHost(host: CIString, cookies: List[HttpCookie]): IO[Unit] =
      normalizeHost(host) match {
        case None => IO.unit
        case Some(key) =>
          if cookies.isEmpty then IO.unit
          else
            IO.delay(cookies.map(cookie => CIString(cookie.getName) -> cookie).toMap).flatMap { incoming =>
              ref.update { jar =>
                jar.updatedWith(key) {
                  case None         => Some(incoming)
                  case Some(exists) => Some(exists ++ incoming)
                }
              }
            }
      }

    override def getCookiesForHost(host: CIString): IO[List[HttpCookie]] =
      normalizeHost(host) match {
        case None => IO.pure(Nil)
        case Some(key) =>
          ref.get.map(_.getOrElse(key, Map.empty).values.toList)
      }

    override def clearCookiesForHost(host: CIString): IO[Unit] =
      normalizeHost(host) match {
        case None      => IO.unit
        case Some(key) => ref.update(_.removed(key))
      }
  }

  /** Creates a pure in-memory cookie store that normalizes known dojo subdomains to their canonical dojo domain
    * while also storing cookies for arbitrary test or non-dojo hosts.
    */
  def inMemory: IO[CookieStore] =
    Ref.of[IO, Map[CIString, Map[CIString, HttpCookie]]](Map.empty).map(new InMemoryCookieStore(_, allHostsKey))

  /** Creates a pure in-memory cookie store pre-populated with host-scoped cookies. */
  def inMemory(initial: Map[CIString, List[HttpCookie]]): IO[CookieStore] =
    for {
      store <- inMemory
      _ <- initial.toList.foldLeft(IO.unit) { case (acc, (host, cookies)) =>
        acc *> store.updateCookiesForHost(host, cookies)
      }
    } yield store

  /** Creates a pure in-memory cookie store restricted to known [[CodeDojo]] hostnames. */
  def inMemoryDojoScoped: IO[CookieStore] =
    Ref.of[IO, Map[CIString, Map[CIString, HttpCookie]]](Map.empty).map(new InMemoryCookieStore(_, dojoOnlyKey))

  private[http] def unsafeInMemoryDojoScoped(): CookieStore =
    new InMemoryCookieStore(
      Ref.unsafe[IO, Map[CIString, Map[CIString, HttpCookie]]](Map.empty),
      dojoOnlyKey
    )

  /** Decorates a [[CookieStore]] so non-empty cookie updates persist the merged cookie set for that host. */
  def withPersistence(
    underlying: CookieStore,
    persist: (CIString, List[HttpCookie]) => IO[Unit]
  ): CookieStore = new CookieStore {
    override def updateCookiesForHost(host: CIString, cookies: List[HttpCookie]): IO[Unit] =
      if cookies.isEmpty then IO.unit
      else
        underlying.updateCookiesForHost(host, cookies) *>
          underlying.getCookiesForHost(host).flatMap { merged =>
            if merged.nonEmpty then persist(host, merged) else IO.unit
          }

    override def getCookiesForHost(host: CIString): IO[List[HttpCookie]] =
      underlying.getCookiesForHost(host)

    override def findCookieForHost(host: CIString, cookieName: CIString): IO[Option[HttpCookie]] =
      underlying.findCookieForHost(host, cookieName)

    override def clearCookiesForHost(host: CIString): IO[Unit] =
      underlying.clearCookiesForHost(host)
  }
}
