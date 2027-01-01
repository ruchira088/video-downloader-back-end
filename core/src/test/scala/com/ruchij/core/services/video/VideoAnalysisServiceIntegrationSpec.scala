package com.ruchij.core.services.video

import cats.effect.{IO, Resource}
import cats.~>
import com.ruchij.core.config.StorageConfiguration
import com.ruchij.core.daos.resource.DoobieFileResourceDao
import com.ruchij.core.daos.videometadata.DoobieVideoMetadataDao
import com.ruchij.core.daos.videometadata.models.VideoSite.YTDownloaderSite
import com.ruchij.core.services.cli.CliCommandRunner
import com.ruchij.core.services.download.DownloadService
import com.ruchij.core.services.download.models.DownloadResult
import com.ruchij.core.services.hashing.MurmurHash3Service
import com.ruchij.core.services.renderer.SpaSiteRenderer
import com.ruchij.core.services.video.models.VideoAnalysisResult
import com.ruchij.core.test.IOSupport.runIO
import com.ruchij.core.test.PostgresTestDatabase
import doobie.ConnectionIO
import fs2.Stream
import org.http4s.client.Client
import org.http4s.implicits.*
import org.http4s.{MediaType, Uri}
import org.scalamock.scalatest.MockFactory
import org.scalatest.OptionValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import scala.concurrent.duration.*

/** Runs VideoAnalysisServiceImpl against real DAOs, on PostgreSQL. */
class VideoAnalysisServiceIntegrationSpec
    extends AnyFlatSpec
    with Matchers
    with MockFactory
    with OptionValues
    with PostgresTestDatabase {

  "metadata" should "replace a thumbnail left behind by a deleted video with the same URL" in runIO {
    val videoUri = uri"https://www.youtube.com/watch?v=abc123"
    val analysisResult =
      VideoAnalysisResult(
        videoUri,
        YTDownloaderSite("youtube"),
        "Sample title",
        5.minutes,
        1000L,
        uri"https://example.com/thumbnail.jpg"
      )

    val youTubeVideoDownloader = mock[YouTubeVideoDownloader[IO]]
    (youTubeVideoDownloader.videoInformation).expects(videoUri).returns(IO.pure(analysisResult)).twice()

    val downloadService = new DownloadService[IO] {
      override def download(url: Uri, fileKey: String): Resource[IO, DownloadResult[IO]] =
        Resource.pure(DownloadResult.create[IO](url, fileKey, 10L, MediaType.image.jpeg)(Stream.empty))
    }

    transactor.use { transaction =>
      given (ConnectionIO ~> IO) = transaction

      val service =
        new VideoAnalysisServiceImpl[IO, ConnectionIO](
          new MurmurHash3Service[IO],
          downloadService,
          youTubeVideoDownloader,
          mock[Client[IO]],
          mock[SpaSiteRenderer[IO]],
          mock[CliCommandRunner[IO]],
          DoobieVideoMetadataDao,
          DoobieFileResourceDao,
          StorageConfiguration("video-folder", "image-folder", List.empty)
        )

      for {
        first <- service.metadata(videoUri).map(_.value)
        // Deleting a video used to leave its thumbnail behind, and such thumbnails are still in the database
        _ <- transaction(DoobieVideoMetadataDao.deleteById(first.id))

        second <- service.metadata(videoUri).map(_.value)
        persisted <- transaction(DoobieVideoMetadataDao.findByUrl(videoUri))
      } yield {
        second.id mustBe first.id
        persisted.value.thumbnail.id mustBe first.thumbnail.id
      }
    }
  }
}
