package com.wenjunhuang.codeepiphany.database

import cats.effect.{ IO, Resource }
import com.zaxxer.hikari.{ HikariConfig, HikariDataSource }
import org.flywaydb.core.Flyway
import org.jooq.{ DSLContext, SQLDialect }
import org.jooq.impl.DSL

import java.nio.file.{ Files, Path }

/** Reusable offline SQLite + Flyway test support supplying a real jOOQ [[DSLContext]]
  * migrated with the production Flyway scripts (`classpath:db/migration`).
  */
object SqliteTestSupport {

  def migratedDSLContext: Resource[IO, DSLContext] =
    Resource
      .make(IO.blocking {
        val dbPath = Files.createTempFile("codeepiphany-test-", ".db")
        val config = new HikariConfig()
        config.setDriverClassName("org.sqlite.JDBC")
        config.setJdbcUrl(s"jdbc:sqlite:${dbPath.toAbsolutePath}")
        config.setPoolName(s"TestPool-${dbPath.getFileName}")
        config.setMaximumPoolSize(1)

        val ds = new HikariDataSource(config)
        try {
          Flyway
            .configure(getClass.getClassLoader)
            .dataSource(ds)
            .locations("classpath:db/migration")
            .load()
            .migrate()
          (dbPath, ds, DSL.using(ds, SQLDialect.SQLITE))
        } catch {
          case e: Throwable =>
            ds.close()
            deleteQuietly(dbPath)
            throw e
        }
      }) { case (dbPath, ds, _) =>
        IO.blocking {
          ds.close()
          deleteQuietly(dbPath)
        }
      }
      .map(_._3)

  def withMigratedDatabase[A](use: DSLContext => IO[A]): IO[A] =
    migratedDSLContext.use(use)

  private def deleteQuietly(path: Path): Unit = {
    try {
      Files.deleteIfExists(path)
      Files.deleteIfExists(Path.of(s"${path.toAbsolutePath}-wal"))
      Files.deleteIfExists(Path.of(s"${path.toAbsolutePath}-shm"))
      ()
    } catch {
      case _: Throwable =>
        path.toFile.deleteOnExit()
    }
  }
}
