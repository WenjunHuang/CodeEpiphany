package com.wenjunhuang.codeepiphany.services.submission

import cats.effect.{ Deferred, IO, Ref }
import cats.effect.testing.scalatest.AsyncIOSpec
import com.wenjunhuang.codeepiphany.database.SqliteTestSupport
import com.wenjunhuang.codeepiphany.database.Tables.*
import com.wenjunhuang.codeepiphany.hackerrank.models.HackerRankContest
import com.wenjunhuang.codeepiphany.model.{
  ChallengeDifficulty,
  CodeDojo,
  Language,
  LanguageVersion,
  OrderDirection,
  SubmissionResult
}
import com.wenjunhuang.codeepiphany.model.newtypes.{ ChallengeId, ChallengeLanguageId, SolutionId, SubmissionId }
import com.wenjunhuang.codeepiphany.utils.{ PageSize, Pagination }
import org.jooq.DSLContext
import org.scalatest.OptionValues
import org.scalatest.freespec.AsyncFreeSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime
import scala.concurrent.duration.*

class SubmissionHistoryQuerySpec extends AsyncFreeSpec with AsyncIOSpec with Matchers with OptionValues {

  private val baseTime = LocalDateTime.of(2026, 5, 1, 10, 0, 0)

  private final case class SeededChallenge(
    challengeId: Long,
    challengeLanguageId: Long,
    solutionId: Long
  )

  private def seedChallenge(
    dsl: DSLContext,
    challengeId: Long,
    challengeLanguageId: Long,
    solutionId: Long,
    dojo: CodeDojo,
    dojoId: String,
    slug: String,
    title: String,
    difficulty: String,
    language: String,
    languageVersion: String = "",
    solutionTitle: String = "Default"
  ): SeededChallenge = {
    dsl
      .newRecord(CHALLENGE)
      .setId(challengeId)
      .setTitle(title)
      .setSlug(slug)
      .setDojo(dojo.value)
      .setDojoid(dojoId)
      .setDifficulty(difficulty)
      .setDescription(s"<p>$title</p>")
      .store()

    dsl
      .newRecord(CHALLENGE_LANGUAGE)
      .setId(challengeLanguageId)
      .setChallengeid(challengeId)
      .setLanguage(language)
      .setLanguageversion(languageVersion)
      .setCodetemplate("")
      .store()

    dsl
      .newRecord(SOLUTION)
      .setId(solutionId)
      .setChallengeid(challengeId)
      .setCreatedatetime(baseTime)
      .setTitle(solutionTitle)
      .setIsdefault(1)
      .store()

    SeededChallenge(challengeId, challengeLanguageId, solutionId)
  }

  private def seedSubmission(
    dsl: DSLContext,
    id: Long,
    seeded: SeededChallenge,
    result: SubmissionResult,
    submitDateTime: LocalDateTime,
    dojoSubmissionId: Option[String] = Some("ext-1"),
    localCode: String = "local code",
    submitCode: String = "submit code",
    message: Option[String] = Some("verdict message"),
    score: Option[String] = None,
    resultDateTime: Option[LocalDateTime] = None
  ): SubmissionId = {
    dsl
      .newRecord(SOLUTION_SUBMISSION)
      .setId(id)
      .setDojosubmissionid(dojoSubmissionId.orNull)
      .setSubmitdatetime(submitDateTime)
      .setLocalcode(localCode)
      .setSubmitcode(submitCode)
      .setResult(result.value)
      .setSolutionid(seeded.solutionId)
      .setChallengelanguageid(seeded.challengeLanguageId)
      .setScore(score.orNull)
      .setMessage(message.orNull)
      .setResultdatetime(resultDateTime.orNull)
      .store()
    SubmissionId(id)
  }

  private def seedAllSixDojosDataset(dsl: DSLContext): Map[CodeDojo, SubmissionId] = {
    val lc = seedChallenge(
      dsl = dsl,
      challengeId = 100L,
      challengeLanguageId = 101L,
      solutionId = 102L,
      dojo = CodeDojo.LeetCode,
      dojoId = "1",
      slug = "two-sum",
      title = "Two Sum",
      difficulty = ChallengeDifficulty.Easy.value,
      language = Language.Java.value,
      languageVersion = "17",
      solutionTitle = "HashMap Approach"
    )
    val lcSub = seedSubmission(
      dsl = dsl,
      id = 1000L,
      seeded = lc,
      result = SubmissionResult.Success,
      submitDateTime = baseTime.plusMinutes(10),
      dojoSubmissionId = Some("lc-9001"),
      localCode = "// local java\nclass Solution {}",
      submitCode = "class Solution { public int[] twoSum(int[] nums, int target) { return null; } }",
      message = Some("Accepted"),
      score = Some("100"),
      resultDateTime = Some(baseTime.plusMinutes(11))
    )
    dsl
      .newRecord(LEETCODE_SUBMISSION)
      .setId(lcSub.value)
      .setMemory(Int.box(42100000))
      .setTotalcorrect(Int.box(63))
      .setTotaltestcases(Int.box(63))
      .setStatusmemory("42.1 MB")
      .setRuntimepercentile(Float.box(98.45f))
      .setMemorypercentile(Float.box(76.20f))
      .setLasttestcase("[2,7,11,15]\n9")
      .setInputformatted("[2,7,11,15], 9")
      .setExpectedoutput("[0,1]")
      .setCodeoutput("[0,1]")
      .setStdoutput("debug-line")
      .setStatusruntime("1 ms")
      .store()

    val lccn = seedChallenge(
      dsl = dsl,
      challengeId = 200L,
      challengeLanguageId = 201L,
      solutionId = 202L,
      dojo = CodeDojo.LeetCodeCN,
      dojoId = "2",
      slug = "add-two-numbers",
      title = "Add Two Numbers",
      difficulty = ChallengeDifficulty.Medium.value,
      language = Language.Python.value,
      languageVersion = "",
      solutionTitle = "Carry Loop"
    )
    val lccnSub = seedSubmission(
      dsl = dsl,
      id = 2000L,
      seeded = lccn,
      result = SubmissionResult.Failure,
      submitDateTime = baseTime.plusMinutes(20),
      dojoSubmissionId = Some("lccn-9002"),
      localCode = "# local py",
      submitCode = "class Solution:\n    pass",
      message = Some("Wrong Answer")
    )
    dsl
      .newRecord(LEETCODE_SUBMISSION)
      .setId(lccnSub.value)
      .setTotalcorrect(Int.box(12))
      .setTotaltestcases(Int.box(1568))
      .setInputformatted("[2,4,3]\n[5,6,4]")
      .setCodeoutput("[7,0,7]")
      .setExpectedoutput("[7,0,8]")
      .store()

    val hr = seedChallenge(
      dsl = dsl,
      challengeId = 300L,
      challengeLanguageId = 301L,
      solutionId = 302L,
      dojo = CodeDojo.HackerRank,
      dojoId = "hr-1",
      slug = "solve-me-first",
      title = "Solve Me First",
      difficulty = ChallengeDifficulty.Hard.value,
      language = Language.Cpp.value,
      languageVersion = "20",
      solutionTitle = "Basic C++"
    )
    dsl
      .newRecord(HACKERRANK_CHALLENGE)
      .setId(hr.challengeId)
      .setContest(HackerRankContest.Master.slug)
      .setContestslug(HackerRankContest.Master.slug)
      .store()
    val hrSub = seedSubmission(
      dsl = dsl,
      id = 3000L,
      seeded = hr,
      result = SubmissionResult.Timeout,
      submitDateTime = baseTime.plusMinutes(30),
      dojoSubmissionId = Some("hr-555111"),
      localCode = "// local cpp",
      submitCode = "int main() { return 0; }",
      message = Some("Terminated due to timeout")
    )
    // Insert out of order by num to confirm sorting by NUM ASC
    dsl
      .newRecord(HACKERRANK_SUBMISSION_CASE)
      .setId(30002L)
      .setSubmissionid(hrSub.value)
      .setNum(Int.box(2))
      .setTestcasemessage("Terminated due to timeout")
      .setStdin("100000")
      .setExpectedoutput("5000050000")
      .setCodecheckersignal(Int.box(9))
      .setCodecheckertime(Float.box(2.0f))
      .setTestcasestatus(Int.box(0))
      .store()
    dsl
      .newRecord(HACKERRANK_SUBMISSION_CASE)
      .setId(30000L)
      .setSubmissionid(hrSub.value)
      .setNum(Int.box(0))
      .setTestcasemessage("Success")
      .setStdin("2 3")
      .setExpectedoutput("5")
      .setCodecheckersignal(Int.box(0))
      .setCodecheckertime(Float.box(0.01f))
      .setTestcasestatus(Int.box(1))
      .store()
    dsl
      .newRecord(HACKERRANK_SUBMISSION_CASE)
      .setId(30001L)
      .setSubmissionid(hrSub.value)
      .setNum(Int.box(1))
      .setTestcasemessage("Success")
      .setStdin("10 20")
      .setExpectedoutput("30")
      .setCodecheckersignal(Int.box(0))
      .setCodecheckertime(Float.box(0.02f))
      .setTestcasestatus(Int.box(1))
      .store()

    val cf = seedChallenge(
      dsl = dsl,
      challengeId = 400L,
      challengeLanguageId = 401L,
      solutionId = 402L,
      dojo = CodeDojo.CodeForces,
      dojoId = "1900A",
      slug = "cover-in-water",
      title = "Cover in Water",
      difficulty = ChallengeDifficulty.CodeDojoDefined(CodeDojo.CodeForces, "800").value,
      language = Language.GO.value,
      languageVersion = "",
      solutionTitle = "Greedy Scan"
    )
    dsl
      .newRecord(CODEFORCES_CHALLENGE)
      .setId(cf.challengeId)
      .setContestid(Long.box(1900L))
      .setIndex("A")
      .setProblemsetname(null)
      .store()
    val cfSub = seedSubmission(
      dsl = dsl,
      id = 4000L,
      seeded = cf,
      result = SubmissionResult.CompilationError,
      submitDateTime = baseTime.plusMinutes(40),
      dojoSubmissionId = Some("222333"),
      localCode = "package main",
      submitCode = "package main\nfunc main() {}",
      message = Some("syntax error")
    )

    val ac = seedChallenge(
      dsl = dsl,
      challengeId = 500L,
      challengeLanguageId = 501L,
      solutionId = 502L,
      dojo = CodeDojo.AtCoder,
      dojoId = "abc300_a",
      slug = "n-choice-question",
      title = "N-choice question",
      difficulty = ChallengeDifficulty.CodeDojoDefined(CodeDojo.AtCoder, "").value,
      language = Language.Rust.value,
      languageVersion = "1.70",
      solutionTitle = "Linear Search"
    )
    dsl
      .newRecord(ATCODER_CHALLENGE)
      .setId(ac.challengeId)
      .setDifficulty(Int.box(120))
      .setContestid("abc300")
      .setProblemindex("A")
      .setTitle("N-choice question")
      .store()
    val acSub = seedSubmission(
      dsl = dsl,
      id = 5000L,
      seeded = ac,
      result = SubmissionResult.MemoryLimitExceeded,
      submitDateTime = baseTime.plusMinutes(50),
      dojoSubmissionId = Some("777888"),
      localCode = "fn main() {}",
      submitCode = "fn main() { println!(\"1\"); }",
      message = Some("MLE on test 4")
    )

    val lg = seedChallenge(
      dsl = dsl,
      challengeId = 600L,
      challengeLanguageId = 601L,
      solutionId = 602L,
      dojo = CodeDojo.LuoGu,
      dojoId = "P1001",
      slug = "a-b-problem",
      title = "A+B Problem",
      difficulty = ChallengeDifficulty.CodeDojoDefined(CodeDojo.LuoGu, "1").value,
      language = Language.Kotlin.value,
      languageVersion = "",
      solutionTitle = "Simple Sum"
    )
    val lgSub = seedSubmission(
      dsl = dsl,
      id = 6000L,
      seeded = lg,
      result = SubmissionResult.OutputLimitExceeded,
      submitDateTime = baseTime.plusMinutes(60),
      dojoSubmissionId = Some("999111"),
      localCode = "fun main() {}",
      submitCode = "fun main() = println(readln())",
      message = None
    )

    Map(
      CodeDojo.LeetCode   -> lcSub,
      CodeDojo.LeetCodeCN -> lccnSub,
      CodeDojo.HackerRank -> hrSub,
      CodeDojo.CodeForces -> cfSub,
      CodeDojo.AtCoder    -> acSub,
      CodeDojo.LuoGu      -> lgSub
    )
  }

  "SubmissionHistoryQuery" - {

    "distinct-language discovery" - {
      "returns an empty list on an empty migrated database" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val query = SubmissionHistoryQuery.fromDSLContext(dsl)
          query.findAvailableLanguages.map(_ shouldBe empty)
        }
      }

      "returns distinct valid languages in ascending order and ignores unknown values" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val query = SubmissionHistoryQuery.fromDSLContext(dsl)

          seedChallenge(dsl, 1L, 11L, 101L, CodeDojo.LeetCode, "1", "s1", "P1", "easy", Language.Python.value, "3.11")
          seedChallenge(dsl, 2L, 12L, 102L, CodeDojo.AtCoder, "2", "s2", "P2", "easy", Language.Cpp.value, "17")
          seedChallenge(dsl, 3L, 13L, 103L, CodeDojo.CodeForces, "3", "s3", "P3", "easy", "CPP", "20")
          seedChallenge(dsl, 4L, 14L, 104L, CodeDojo.LuoGu, "4", "s4", "P4", "easy", Language.Java.value, "17")
          seedChallenge(dsl, 5L, 15L, 105L, CodeDojo.HackerRank, "5", "s5", "P5", "easy", "not-a-real-lang", "")

          query.findAvailableLanguages.map { langs =>
            langs shouldBe List(Language.Cpp, Language.Java, Language.Python)
          }
        }
      }
    }

    "submission-log filtering" - {
      "filters by single and multiple dojos, languages, challenge IDs, challenge keywords, and combined criteria" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val query = SubmissionHistoryQuery.fromDSLContext(dsl)
          seedAllSixDojosDataset(dsl)

          for {
            allPage <- query.searchSubmissionLog(SubmissionLogCriteria(), Pagination())
            dojoPage <- query.searchSubmissionLog(
              SubmissionLogCriteria(dojos = List(CodeDojo.LeetCode, CodeDojo.AtCoder)),
              Pagination()
            )
            langPage <- query.searchSubmissionLog(
              SubmissionLogCriteria(languages = List(Language.Cpp, Language.Kotlin)),
              Pagination()
            )
            challengeIdPage <- query.searchSubmissionLog(
              SubmissionLogCriteria(challengeIds = List(ChallengeId(100L), ChallengeId(400L))),
              Pagination()
            )
            titleKeywordPage <- query.searchSubmissionLog(
              SubmissionLogCriteria(challengeKeyword = Some("  two sum  ")),
              Pagination()
            )
            slugKeywordPage <- query.searchSubmissionLog(
              SubmissionLogCriteria(challengeKeyword = Some("SOLVE-ME")),
              Pagination()
            )
            dojoIdKeywordPage <- query.searchSubmissionLog(
              SubmissionLogCriteria(challengeKeyword = Some("p1001")),
              Pagination()
            )
            combinedPage <- query.searchSubmissionLog(
              SubmissionLogCriteria(
                dojos = List(CodeDojo.LeetCode, CodeDojo.LeetCodeCN),
                languages = List(Language.Python),
                challengeKeyword = Some("numbers")
              ),
              Pagination()
            )
            emptyMatchPage <- query.searchSubmissionLog(
              SubmissionLogCriteria(
                dojos = List(CodeDojo.AtCoder),
                languages = List(Language.Java)
              ),
              Pagination()
            )
          } yield {
            allPage.pagination.totalSize shouldBe 6
            allPage.items.map(_.dojo) shouldBe List(
              CodeDojo.LuoGu,
              CodeDojo.AtCoder,
              CodeDojo.CodeForces,
              CodeDojo.HackerRank,
              CodeDojo.LeetCodeCN,
              CodeDojo.LeetCode
            )
            // Verify nullable message normalized and MLE/OLE verdicts + empty AtCoder difficulty preserved
            val luoguEntry = allPage.items.head
            luoguEntry.result shouldBe SubmissionResult.OutputLimitExceeded
            luoguEntry.resultMessage shouldBe ""
            luoguEntry.challengeTitle shouldBe "A+B Problem"
            luoguEntry.solution shouldBe "Simple Sum"

            val atcoderEntry = allPage.items(1)
            atcoderEntry.result shouldBe SubmissionResult.MemoryLimitExceeded
            atcoderEntry.difficulty shouldBe ChallengeDifficulty.CodeDojoDefined(CodeDojo.AtCoder, "")

            dojoPage.pagination.totalSize shouldBe 2
            dojoPage.items.map(_.dojo) shouldBe List(CodeDojo.AtCoder, CodeDojo.LeetCode)

            langPage.pagination.totalSize shouldBe 2
            langPage.items.map(_.language) shouldBe List(Language.Kotlin, Language.Cpp)

            challengeIdPage.pagination.totalSize shouldBe 2
            challengeIdPage.items.map(_.challengeId) shouldBe List(ChallengeId(400L), ChallengeId(100L))

            titleKeywordPage.pagination.totalSize shouldBe 1
            titleKeywordPage.items.head.challengeTitle shouldBe "Two Sum"

            slugKeywordPage.pagination.totalSize shouldBe 1
            slugKeywordPage.items.head.dojo shouldBe CodeDojo.HackerRank

            dojoIdKeywordPage.pagination.totalSize shouldBe 1
            dojoIdKeywordPage.items.head.dojo shouldBe CodeDojo.LuoGu

            combinedPage.pagination.totalSize shouldBe 1
            combinedPage.items.head.dojo shouldBe CodeDojo.LeetCodeCN

            emptyMatchPage.pagination.totalSize shouldBe 0
            emptyMatchPage.items shouldBe empty
          }
        }
      }
    }

    "all five sort orders" - {
      "sorts accurately in both ascending and descending directions across all SubmissionLogOrderBy fields" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val query = SubmissionHistoryQuery.fromDSLContext(dsl)
          seedAllSixDojosDataset(dsl)

          def fetchIds(field: SubmissionLogOrderBy, dir: OrderDirection): IO[List[SubmissionLogEntry]] =
            query
              .searchSubmissionLog(
                SubmissionLogCriteria(orderBy = Some((field, dir))),
                Pagination(pageSize = PageSize.Fifty)
              )
              .map(_.items)

          for {
            dojoAsc   <- fetchIds(SubmissionLogOrderBy.CodeDojoField, OrderDirection.Ascending)
            dojoDesc  <- fetchIds(SubmissionLogOrderBy.CodeDojoField, OrderDirection.Descending)
            langAsc   <- fetchIds(SubmissionLogOrderBy.LanguageField, OrderDirection.Ascending)
            langDesc  <- fetchIds(SubmissionLogOrderBy.LanguageField, OrderDirection.Descending)
            diffAsc   <- fetchIds(SubmissionLogOrderBy.DifficultyField, OrderDirection.Ascending)
            diffDesc  <- fetchIds(SubmissionLogOrderBy.DifficultyField, OrderDirection.Descending)
            resAsc    <- fetchIds(SubmissionLogOrderBy.SubmissionResultField, OrderDirection.Ascending)
            resDesc   <- fetchIds(SubmissionLogOrderBy.SubmissionResultField, OrderDirection.Descending)
            timeAsc   <- fetchIds(SubmissionLogOrderBy.SubmissionDateTimeField, OrderDirection.Ascending)
            timeDesc  <- fetchIds(SubmissionLogOrderBy.SubmissionDateTimeField, OrderDirection.Descending)
            unsorted  <- query.searchSubmissionLog(SubmissionLogCriteria(orderBy = None), Pagination())
          } yield {
            dojoAsc.map(_.dojo.value) shouldBe dojoAsc.map(_.dojo.value).sorted
            dojoDesc.map(_.dojo.value) shouldBe dojoAsc.map(_.dojo.value).reverse

            langAsc.map(_.language.value) shouldBe langAsc.map(_.language.value).sorted
            langDesc.map(_.language.value) shouldBe langAsc.map(_.language.value).reverse

            diffAsc.map(_.difficulty.value) shouldBe diffAsc.map(_.difficulty.value).sorted
            diffDesc.map(_.difficulty.value) shouldBe diffAsc.map(_.difficulty.value).reverse

            resAsc.map(_.result.value) shouldBe resAsc.map(_.result.value).sorted
            resDesc.map(_.result.value) shouldBe resAsc.map(_.result.value).reverse

            timeAsc.flatMap(_.submissionDateTime) shouldBe timeAsc.flatMap(_.submissionDateTime).sorted
            timeDesc.flatMap(_.submissionDateTime) shouldBe timeAsc.flatMap(_.submissionDateTime).reverse

            unsorted.pagination.totalSize shouldBe 6
            unsorted.items should have size 6
          }
        }
      }
    }

    "pagination boundaries" - {
      "handles empty results, exact page boundaries, multi-page slices, and out-of-range pages deterministically" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val query = SubmissionHistoryQuery.fromDSLContext(dsl)

          for {
            emptyPage <- query.searchSubmissionLog(SubmissionLogCriteria(), Pagination())
            _ <- IO.blocking {
              val seeded = seedChallenge(
                dsl = dsl,
                challengeId = 700L,
                challengeLanguageId = 701L,
                solutionId = 702L,
                dojo = CodeDojo.CodeForces,
                dojoId = "1901A",
                slug = "line-trip",
                title = "Line Trip",
                difficulty = ChallengeDifficulty.Easy.value,
                language = Language.Cpp.value
              )
              // Seed 25 submissions with tied timestamps on pairs to verify deterministic tie-breaking across pages
              (1 to 25).foreach { idx =>
                seedSubmission(
                  dsl = dsl,
                  id = 7000L + idx,
                  seeded = seeded,
                  result = SubmissionResult.Success,
                  submitDateTime = baseTime.plusMinutes((idx / 2).toLong),
                  dojoSubmissionId = Some(s"cf-$idx")
                )
              }
            }
            page1 <- query.searchSubmissionLog(
              SubmissionLogCriteria(),
              Pagination(currentPage = 1, pageSize = PageSize.Twenty)
            )
            page2 <- query.searchSubmissionLog(
              SubmissionLogCriteria(),
              Pagination(currentPage = 2, pageSize = PageSize.Twenty)
            )
            page3 <- query.searchSubmissionLog(
              SubmissionLogCriteria(),
              Pagination(currentPage = 3, pageSize = PageSize.Twenty)
            )
            pageAll <- query.searchSubmissionLog(
              SubmissionLogCriteria(),
              Pagination(currentPage = 1, pageSize = PageSize.Fifty)
            )
            // Exact boundary: filter to 20 rows via a second challenge
            _ <- IO.blocking {
              val exactSeeded = seedChallenge(
                dsl = dsl,
                challengeId = 800L,
                challengeLanguageId = 801L,
                solutionId = 802L,
                dojo = CodeDojo.AtCoder,
                dojoId = "abc301_a",
                slug = "overall-winner",
                title = "Overall Winner",
                difficulty = ChallengeDifficulty.Easy.value,
                language = Language.Java.value
              )
              (1 to 20).foreach { idx =>
                seedSubmission(
                  dsl = dsl,
                  id = 8000L + idx,
                  seeded = exactSeeded,
                  result = SubmissionResult.InternalError,
                  submitDateTime = baseTime.plusSeconds(idx.toLong)
                )
              }
            }
            exactPage1 <- query.searchSubmissionLog(
              SubmissionLogCriteria(challengeIds = List(ChallengeId(800L))),
              Pagination(currentPage = 1, pageSize = PageSize.Twenty)
            )
            exactPage2 <- query.searchSubmissionLog(
              SubmissionLogCriteria(challengeIds = List(ChallengeId(800L))),
              Pagination(currentPage = 2, pageSize = PageSize.Twenty)
            )
          } yield {
            emptyPage.pagination.totalSize shouldBe 0
            emptyPage.pagination.totalPages shouldBe 1
            emptyPage.items shouldBe empty

            page1.pagination.totalSize shouldBe 25
            page1.pagination.totalPages shouldBe 2
            page1.items should have size 20

            page2.pagination.totalSize shouldBe 25
            page2.items should have size 5

            page3.pagination.totalSize shouldBe 25
            page3.items shouldBe empty

            val combinedIds = (page1.items ++ page2.items).map(_.id)
            combinedIds.distinct should have size 25
            combinedIds shouldBe pageAll.items.map(_.id)

            exactPage1.pagination.totalSize shouldBe 20
            exactPage1.pagination.totalPages shouldBe 1
            exactPage1.items should have size 20
            exactPage1.items.head.result shouldBe SubmissionResult.InternalError
            exactPage2.pagination.totalSize shouldBe 20
            exactPage2.items shouldBe empty
          }
        }
      }
    }

    "8-table detail hydration across all six dojos" - {
      "hydrates LeetCode, LeetCodeCN, HackerRank, CodeForces, AtCoder, and LuoGu details with pre-resolved URLs and platform metrics" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val query = SubmissionHistoryQuery.fromDSLContext(dsl)
          val ids   = seedAllSixDojosDataset(dsl)

          for {
            lcDetail   <- query.findSubmissionDetail(ids(CodeDojo.LeetCode))
            lccnDetail <- query.findSubmissionDetail(ids(CodeDojo.LeetCodeCN))
            hrDetail   <- query.findSubmissionDetail(ids(CodeDojo.HackerRank))
            cfDetail   <- query.findSubmissionDetail(ids(CodeDojo.CodeForces))
            acDetail   <- query.findSubmissionDetail(ids(CodeDojo.AtCoder))
            lgDetail   <- query.findSubmissionDetail(ids(CodeDojo.LuoGu))
            missing    <- query.findSubmissionDetail(SubmissionId(999999L))
          } yield {
            // 1. LeetCode
            val lc = lcDetail.value
            lc.id shouldBe ids(CodeDojo.LeetCode)
            lc.dojo shouldBe CodeDojo.LeetCode
            lc.challengeId shouldBe ChallengeId(100L)
            lc.challengeTitle shouldBe "Two Sum"
            lc.challengeSlug shouldBe "two-sum"
            lc.challengeDojoId shouldBe "1"
            lc.solutionId shouldBe SolutionId(102L)
            lc.solutionTitle shouldBe Some("HashMap Approach")
            lc.challengeLanguageId shouldBe ChallengeLanguageId(101L)
            lc.language shouldBe Language.Java
            lc.languageVersion shouldBe LanguageVersion.SpecificVersion("17")
            lc.dojoSubmissionId shouldBe Some("lc-9001")
            lc.result shouldBe SubmissionResult.Success
            lc.score shouldBe Some("100")
            lc.message shouldBe "Accepted"
            lc.submitDateTime shouldBe Some(baseTime.plusMinutes(10))
            lc.resultDateTime shouldBe Some(baseTime.plusMinutes(11))
            lc.detailUrl shouldBe Some("https://leetcode.com/problems/two-sum/submissions/lc-9001/")
            lc.platformDetail shouldBe SubmissionPlatformDetail.LeetCode(
              Some(
                LeetCodeSubmissionMetrics(
                  memory = Some(42100000),
                  totalCorrect = Some(63),
                  totalTestcases = Some(63),
                  statusMemory = Some("42.1 MB"),
                  runtimePercentile = Some(98.45f),
                  memoryPercentile = Some(76.20f),
                  lastTestcase = Some("[2,7,11,15]\n9"),
                  inputFormatted = Some("[2,7,11,15], 9"),
                  expectedOutput = Some("[0,1]"),
                  codeOutput = Some("[0,1]"),
                  stdOutput = Some("debug-line"),
                  statusRuntime = Some("1 ms")
                )
              )
            )

            // 2. LeetCodeCN
            val lccn = lccnDetail.value
            lccn.dojo shouldBe CodeDojo.LeetCodeCN
            lccn.detailUrl shouldBe Some("https://leetcode.cn/problems/add-two-numbers/submissions/lccn-9002/")
            lccn.result shouldBe SubmissionResult.Failure
            lccn.platformDetail match {
              case SubmissionPlatformDetail.LeetCode(Some(metrics)) =>
                metrics.totalCorrect shouldBe Some(12)
                metrics.totalTestcases shouldBe Some(1568)
                metrics.inputFormatted shouldBe Some("[2,4,3]\n[5,6,4]")
                metrics.codeOutput shouldBe Some("[7,0,7]")
                metrics.expectedOutput shouldBe Some("[7,0,8]")
                metrics.statusRuntime shouldBe None
              case other => fail(s"Unexpected platform detail: $other")
            }

            // 3. HackerRank (Master contest + ordered test cases)
            val hr = hrDetail.value
            hr.dojo shouldBe CodeDojo.HackerRank
            hr.detailUrl shouldBe Some("https://hackerrank.com/challenges/solve-me-first/submissions/code/hr-555111")
            hr.platformDetail match {
              case detail @ SubmissionPlatformDetail.HackerRank(contestSlug, cases) =>
                contestSlug shouldBe None
                cases.map(_.num) shouldBe List(0, 1, 2)
                cases.map(_.isPassed) shouldBe List(true, true, false)
                detail.passedCaseCount shouldBe 2
                detail.totalCaseCount shouldBe 3
                cases.last.testcaseMessage shouldBe Some("Terminated due to timeout")
                cases.last.codecheckerSignal shouldBe Some(9)
                cases.last.codecheckerTime shouldBe Some(2.0f)
                cases.head.stdIn shouldBe Some("2 3")
                cases.head.expectedOutput shouldBe Some("5")
              case other => fail(s"Unexpected platform detail: $other")
            }

            // 4. CodeForces (standard problemset)
            val cf = cfDetail.value
            cf.dojo shouldBe CodeDojo.CodeForces
            cf.detailUrl shouldBe Some("https://codeforces.com/problemset/submission/1900/222333")
            cf.platformDetail shouldBe SubmissionPlatformDetail.CodeForces(
              contestId = Some(1900L),
              problemIndex = Some("A"),
              problemsetName = None
            )

            // 5. AtCoder
            val ac = acDetail.value
            ac.dojo shouldBe CodeDojo.AtCoder
            ac.result shouldBe SubmissionResult.MemoryLimitExceeded
            ac.detailUrl shouldBe Some("https://atcoder.jp/contests/abc300/submissions/777888/")
            ac.platformDetail shouldBe SubmissionPlatformDetail.AtCoder(
              contestId = Some("abc300"),
              problemId = "abc300_a",
              problemIndex = Some("A")
            )

            // 6. LuoGu
            val lg = lgDetail.value
            lg.dojo shouldBe CodeDojo.LuoGu
            lg.result shouldBe SubmissionResult.OutputLimitExceeded
            lg.message shouldBe ""
            lg.detailUrl shouldBe Some("https://luogu.com.cn/record/999111")
            lg.platformDetail shouldBe SubmissionPlatformDetail.LuoGu

            // Missing ID
            missing shouldBe None
          }
        }
      }

      "resolves HackerRank ProjectEuler and CodeForces named problemset URLs and handles missing optional rows cleanly" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val query = SubmissionHistoryQuery.fromDSLContext(dsl)

          // HackerRank ProjectEuler
          val euler = seedChallenge(
            dsl, 901L, 911L, 921L, CodeDojo.HackerRank, "euler001", "euler001", "Multiples of 3 and 5", "easy",
            Language.Python.value
          )
          dsl
            .newRecord(HACKERRANK_CHALLENGE)
            .setId(euler.challengeId)
            .setContest(HackerRankContest.ProjectEuler.slug)
            .setContestslug(HackerRankContest.ProjectEuler.slug)
            .store()
          val eulerSub = seedSubmission(dsl, 9001L, euler, SubmissionResult.Success, baseTime, Some("pe-77"))

          // CodeForces acmsguru problemset
          val guru = seedChallenge(
            dsl, 902L, 912L, 922L, CodeDojo.CodeForces, "99999100", "a-plus-b", "A+B", "easy",
            Language.Cpp.value
          )
          dsl
            .newRecord(CODEFORCES_CHALLENGE)
            .setId(guru.challengeId)
            .setContestid(Long.box(99999L))
            .setIndex("100")
            .setProblemsetname("acmsguru")
            .store()
          val guruSub = seedSubmission(dsl, 9002L, guru, SubmissionResult.Success, baseTime, Some("guru-88"))

          // LeetCode Processing submission without LEETCODE_SUBMISSION row and without dojoSubmissionId
          val pendingLc = seedChallenge(
            dsl, 903L, 913L, 923L, CodeDojo.LeetCode, "3", "longest-substring", "Longest Substring", "medium",
            Language.Java.value
          )
          val pendingLcSub = seedSubmission(
            dsl,
            9003L,
            pendingLc,
            SubmissionResult.Unknown,
            baseTime,
            dojoSubmissionId = None,
            message = Some("Network error")
          )

          // CodeForces submission missing CODEFORCES_CHALLENGE companion row
          val orphanCf = seedChallenge(
            dsl, 904L, 914L, 924L, CodeDojo.CodeForces, "1999Z", "orphan", "Orphan CF", "hard",
            Language.GO.value
          )
          val orphanCfSub = seedSubmission(dsl, 9004L, orphanCf, SubmissionResult.Failure, baseTime, Some("cf-99"))

          // HackerRank submission missing HACKERRANK_CHALLENGE companion row (must not NPE)
          val orphanHr = seedChallenge(
            dsl, 905L, 915L, 925L, CodeDojo.HackerRank, "hr-orphan", "orphan-hr", "Orphan HR", "easy",
            "CPP"
          )
          val orphanHrSub = seedSubmission(dsl, 9005L, orphanHr, SubmissionResult.Success, baseTime, Some("hr-99"))

          // AtCoder submission missing ATCODER_CHALLENGE companion row + whitespace dojoSubmissionId
          val orphanAc = seedChallenge(
            dsl, 906L, 916L, 926L, CodeDojo.AtCoder, "abc999_a", "orphan-ac", "Orphan AC", "easy",
            Language.Rust.value
          )
          val orphanAcSub = seedSubmission(dsl, 9006L, orphanAc, SubmissionResult.Success, baseTime, Some("   "))

          // HackerRank fallback when CONTEST is blank and CONTESTSLUG has projecteuler
          val hrFallback = seedChallenge(
            dsl, 907L, 917L, 927L, CodeDojo.HackerRank, "euler002", "euler002", "Even Fibonacci", "easy",
            Language.Python.value
          )
          dsl
            .newRecord(HACKERRANK_CHALLENGE)
            .setId(hrFallback.challengeId)
            .setContest("")
            .setContestslug(HackerRankContest.ProjectEuler.slug)
            .store()
          val hrFallbackSub = seedSubmission(dsl, 9007L, hrFallback, SubmissionResult.Success, baseTime, Some("pe-88"))

          for {
            eulerDetail      <- query.findSubmissionDetail(eulerSub)
            guruDetail       <- query.findSubmissionDetail(guruSub)
            pendingLcDetail  <- query.findSubmissionDetail(pendingLcSub)
            orphanCfDetail   <- query.findSubmissionDetail(orphanCfSub)
            orphanHrDetail   <- query.findSubmissionDetail(orphanHrSub)
            orphanAcDetail   <- query.findSubmissionDetail(orphanAcSub)
            hrFallbackDetail <- query.findSubmissionDetail(hrFallbackSub)
            ciLangPage <- query.searchSubmissionLog(
              SubmissionLogCriteria(languages = List(Language.Cpp), challengeIds = List(ChallengeId(905L))),
              Pagination()
            )
          } yield {
            eulerDetail.value.detailUrl shouldBe Some(
              "https://hackerrank.com/contests/projecteuler/challenges/euler001/submissions/code/pe-77"
            )
            eulerDetail.value.platformDetail shouldBe SubmissionPlatformDetail.HackerRank(
              contestSlug = Some("projecteuler"),
              cases = Nil
            )

            guruDetail.value.detailUrl shouldBe Some(
              "https://codeforces.com/problemsets/acmsguru/submission/99999/guru-88"
            )
            guruDetail.value.platformDetail shouldBe SubmissionPlatformDetail.CodeForces(
              contestId = Some(99999L),
              problemIndex = Some("100"),
              problemsetName = Some("acmsguru")
            )

            pendingLcDetail.value.detailUrl shouldBe None
            pendingLcDetail.value.dojoSubmissionId shouldBe None
            pendingLcDetail.value.result shouldBe SubmissionResult.Unknown
            pendingLcDetail.value.message shouldBe "Network error"
            pendingLcDetail.value.platformDetail shouldBe SubmissionPlatformDetail.LeetCode(None)

            orphanCfDetail.value.detailUrl shouldBe None
            orphanCfDetail.value.platformDetail shouldBe SubmissionPlatformDetail.CodeForces(None, None, None)

            orphanHrDetail.value.detailUrl shouldBe Some(
              "https://hackerrank.com/challenges/orphan-hr/submissions/code/hr-99"
            )
            orphanHrDetail.value.platformDetail shouldBe SubmissionPlatformDetail.HackerRank(None, Nil)

            orphanAcDetail.value.dojoSubmissionId shouldBe None
            orphanAcDetail.value.detailUrl shouldBe None
            orphanAcDetail.value.platformDetail shouldBe SubmissionPlatformDetail.AtCoder(None, "abc999_a", None)

            hrFallbackDetail.value.detailUrl shouldBe Some(
              "https://hackerrank.com/contests/projecteuler/challenges/euler002/submissions/code/pe-88"
            )
            hrFallbackDetail.value.platformDetail shouldBe SubmissionPlatformDetail.HackerRank(
              contestSlug = Some("projecteuler"),
              cases = Nil
            )

            ciLangPage.pagination.totalSize shouldBe 1
            ciLangPage.items.head.language shouldBe Language.Cpp
          }
        }
      }
    }

    "CancellableStream-backed detail selection stream" - {
      "debounces rapid selections and hydrates only the final selected submission from SQLite" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val query = SubmissionHistoryQuery.fromDSLContext(dsl)
          val ids   = seedAllSixDojosDataset(dsl)

          for {
            emittedRef <- Ref.of[IO, List[Option[SubmissionDetail]]](Nil)
            done       <- Deferred[IO, Unit]
            _ <- query
              .detailSelectionStream(
                onDetail = detail => emittedRef.update(_ :+ detail) *> done.complete(()).void,
                debounceTime = 80.millis
              )
              .use { queue =>
                for {
                  _ <- queue.offer(Some(Some(ids(CodeDojo.LeetCode))))
                  _ <- IO.sleep(15.millis)
                  _ <- queue.offer(Some(Some(ids(CodeDojo.HackerRank))))
                  _ <- IO.sleep(15.millis)
                  _ <- queue.offer(Some(Some(ids(CodeDojo.AtCoder))))
                  _ <- done.get.timeout(3.seconds)
                  _ <- IO.sleep(50.millis)
                } yield ()
              }
            emitted <- emittedRef.get
          } yield {
            emitted should have size 1
            emitted.head.value.dojo shouldBe CodeDojo.AtCoder
            emitted.head.value.detailUrl shouldBe Some("https://atcoder.jp/contests/abc300/submissions/777888/")
          }
        }
      }

      "cancels an in-flight slow detail load when a newer selection arrives and supports clearing and error recovery" in {
        SqliteTestSupport.withMigratedDatabase { dsl =>
          val query = SubmissionHistoryQuery.fromDSLContext(dsl)
          val ids   = seedAllSixDojosDataset(dsl)
          val firstId  = ids(CodeDojo.LeetCode)
          val secondId = ids(CodeDojo.LuoGu)
          val failId   = SubmissionId(424242L)

          for {
            firstStarted  <- Deferred[IO, Unit]
            firstCanceled <- Ref.of[IO, Boolean](false)
            emittedRef    <- Ref.of[IO, List[Option[SubmissionId]]](Nil)
            errorsRef     <- Ref.of[IO, List[String]](Nil)
            secondEmitted <- Deferred[IO, Unit]
            cleared       <- Deferred[IO, Unit]
            recovered     <- Deferred[IO, Unit]
            loadDetail: (SubmissionId => IO[Option[SubmissionDetail]]) = {
              case id if id == firstId =>
                (firstStarted.complete(()) *> IO.sleep(2.seconds) *> query.findSubmissionDetail(id))
                  .onCancel(firstCanceled.set(true))
              case id if id == failId =>
                IO.raiseError(new RuntimeException("boom"))
              case id =>
                query.findSubmissionDetail(id)
            }
            _ <- SubmissionHistoryQuery
              .detailSelectionStream(
                loadDetail = loadDetail,
                onDetail = detail =>
                  emittedRef.update(_ :+ detail.map(_.id)) *> (detail.map(_.id) match {
                    case Some(id) if id == secondId => secondEmitted.complete(()).void
                    case None                       => cleared.complete(()).void
                    case Some(id) if id == ids(CodeDojo.CodeForces) => recovered.complete(()).void
                    case _                                          => IO.unit
                  }),
                onError = err => errorsRef.update(_ :+ err.getMessage),
                debounceTime = 0.millis
              )
              .use { queue =>
                for {
                  _ <- queue.offer(Some(Some(firstId)))
                  _ <- firstStarted.get.timeout(3.seconds)
                  _ <- queue.offer(Some(Some(secondId)))
                  _ <- secondEmitted.get.timeout(3.seconds)
                  _ <- queue.offer(Some(None))
                  _ <- cleared.get.timeout(3.seconds)
                  _ <- queue.offer(Some(Some(failId)))
                  _ <- IO.sleep(50.millis)
                  _ <- queue.offer(Some(Some(ids(CodeDojo.CodeForces))))
                  _ <- recovered.get.timeout(3.seconds)
                } yield ()
              }
            canceled <- firstCanceled.get
            emitted  <- emittedRef.get
            errors   <- errorsRef.get
          } yield {
            canceled shouldBe true
            emitted shouldBe List(Some(secondId), None, Some(ids(CodeDojo.CodeForces)))
            errors shouldBe List("boom")
          }
        }
      }
    }
  }
}
