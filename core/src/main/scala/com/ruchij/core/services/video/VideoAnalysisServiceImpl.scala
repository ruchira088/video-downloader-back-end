package com.ruchij.core.services.video

import cats.data.Kleisli
import cats.effect.{Async, Concurrent, MonadCancelThrow, Sync}
import cats.implicits.*
import cats.{Applicative, ApplicativeError, Monad, MonadError, ~>}
import com.ruchij.core.config.StorageConfiguration
import com.ruchij.core.daos.resource.FileResourceDao
import com.ruchij.core.daos.resource.models.FileResource
import com.ruchij.core.daos.videometadata.VideoMetadataDao
import com.ruchij.core.daos.videometadata.models.CustomVideoSite.{HtmlCustomVideoSite, Selector, SpaCustomVideoSite}
import com.ruchij.core.daos.videometadata.models.{CustomVideoSite, VideoMetadata, VideoSite, WebPage}
import com.ruchij.core.exceptions.{ExternalServiceException, ResourceNotFoundException, ValidationException}
import com.ruchij.core.logging.Logger
import com.ruchij.core.services.cli.CliCommandRunner
import com.ruchij.core.services.download.DownloadService
import com.ruchij.core.services.hashing.HashingService
import com.ruchij.core.services.renderer.SpaSiteRenderer
import com.ruchij.core.services.video.VideoAnalysisService.{Existing, NewlyCreated, VideoMetadataResult}
import com.ruchij.core.services.video.models.VideoAnalysisResult
import com.ruchij.core.types.FunctionKTypes.{given, *}
import com.ruchij.core.types.Clock
import com.ruchij.core.utils.Http4sUtils
import org.http4s.Method.{GET, HEAD}
import org.http4s.Uri
import org.http4s.client.Client
import org.http4s.client.dsl.Http4sClientDsl
import org.http4s.headers.`Content-Length`
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

import java.util.concurrent.TimeUnit
import scala.concurrent.duration.FiniteDuration

class VideoAnalysisServiceImpl[F[_]: Async: Clock, T[_]: Monad](
  hashingService: HashingService[F],
  downloadService: DownloadService[F],
  youTubeVideoDownloader: YouTubeVideoDownloader[F],
  client: Client[F],
  spaSiteRenderer: SpaSiteRenderer[F],
  cliCommandRunner: CliCommandRunner[F],
  videoMetadataDao: VideoMetadataDao[T],
  fileResourceDao: FileResourceDao[T],
  storageConfiguration: StorageConfiguration
)(using transaction: T ~> F)
    extends VideoAnalysisService[F] {

  private val logger = Logger[VideoAnalysisServiceImpl[F, T]]

  private val clientDsl = Http4sClientDsl[F]
  import clientDsl.*

  override def metadata(uri: Uri): F[VideoMetadataResult] =
    for {
      videoSite <- VideoSite.fromUri(uri).toType[F, Throwable]
      processedUri <- videoSite.processUri[F](uri)

      videoMetadataOpt <- transaction(videoMetadataDao.findByUrl(processedUri))

      result <- videoMetadataOpt.fold[F[VideoMetadataResult]](
        createMetadata(processedUri, videoSite).map(NewlyCreated.apply)
      ) { videoMetadata =>
        Applicative[F].pure[VideoMetadataResult](Existing(videoMetadata))
      }

    } yield result

  private def createMetadata(uri: Uri, videoSite: VideoSite): F[VideoMetadata] =
    for {
      videoAnalysisResult @ VideoAnalysisResult(processedUri, videoSite, title, duration, size, thumbnailUri) <-
        analyze(uri, videoSite)

      _ <- logger.info[F](s"Uri=${processedUri.renderString} Result=$videoAnalysisResult")

      videoId <- hashingService
        .hash(processedUri.renderString)
        .product(hashingService.hash(title))
        .map { case (urlHash, titleHash) => s"${videoSite.name.toLowerCase}-$urlHash$titleHash" }

      timestamp <- Clock[F].timestamp

      thumbnailFileName = thumbnailUri.path.segments.lastOption.map(_.encoded).getOrElse("thumbnail.unknown")
      filePath = s"${storageConfiguration.imageFolder}/thumbnail-$videoId-$thumbnailFileName"

      thumbnail <- downloadService
        .download(thumbnailUri, filePath)
        .use { downloadResult =>
          downloadResult.data.compile.drain
            .productR(hashingService.hash(thumbnailUri.renderString).map(hash => s"$videoId-$hash"))
            .map { fileId =>
              FileResource(
                fileId,
                timestamp,
                downloadResult.downloadedFileKey,
                downloadResult.mediaType,
                downloadResult.size
              )
            }
        }

      videoMetadata = VideoMetadata(processedUri, videoId, videoSite, title, duration, size, thumbnail)

      _ <-
        MonadCancelThrow[F].recoverWith {
          transaction {
            // A deleted video may have left its thumbnail behind, which has the same ID and path. If the thumbnail is in
            // use instead, a concurrent request added the video, and the database refuses to delete it.
            fileResourceDao
              .findByPath(thumbnail.path)
              .flatMap(_.traverse_(leftover => fileResourceDao.deleteById(leftover.id)))
              .productR(fileResourceDao.insert(thumbnail))
              .productR(videoMetadataDao.insert(videoMetadata))
          }
        } { case exception =>
          // A concurrent request may have inserted the same metadata between the lookup and the insert
          withTimeout(FiniteDuration(3, TimeUnit.SECONDS)) {
            transaction { videoMetadataDao.findByUrl(videoMetadata.url) }
              .flatMap {
                case None => MonadCancelThrow[F].raiseError(exception)
                case _ => Applicative[F].pure(0)
              }
          }
        }

    } yield videoMetadata

  override def analyze(uri: Uri): F[VideoAnalysisResult] =
    for {
      videoSite <- VideoSite.fromUri(uri).toType[F, Throwable]
      processedUri <- videoSite.processUri[F](uri)
      videoAnalysisResult <- analyze(processedUri, videoSite)
    } yield videoAnalysisResult

  private def analyze(processedUri: Uri, videoSite: VideoSite): F[VideoAnalysisResult] =
    retryOnFailure(
      retries = 3,
      timeout = FiniteDuration(30, TimeUnit.SECONDS),
      isRetryable = throwable => !throwable.isInstanceOf[ResourceNotFoundException],
      failureMessage =
        throwable => s"Error occurred when analyzing uri=$processedUri. ${throwable.getMessage}. Retrying..."
    ) {
      videoSite match {
        case customVideoSite: CustomVideoSite =>
          for {
            document <- customVideoSiteHtmlDocument(processedUri, customVideoSite)
            videoAnalysisResult <- analyzeCustomVideoSite(processedUri, customVideoSite).run(
              WebPage(processedUri, document)
            )
          } yield videoAnalysisResult

        case VideoSite.Local =>
          ApplicativeError[F, Throwable].raiseError {
            ValidationException("Unable to analyse local URLs")
          }

        case _ => youTubeVideoDownloader.videoInformation(processedUri)
      }
    }

  override def downloadUri(uri: Uri): F[Uri] =
    VideoSite
      .fromUri(uri)
      .toType[F, Throwable]
      .flatMap {
        case htmlVideoSite: HtmlCustomVideoSite =>
          for {
            document <- customVideoSiteHtmlDocument(uri, htmlVideoSite)
            downloadUri <- htmlVideoSite.downloadUri[F].run(WebPage(uri, document))
          } yield downloadUri

        case spaCustomVideoSite: SpaCustomVideoSite =>
          spaCustomVideoSite.downloadUri[F](uri, spaSiteRenderer)

        case _ =>
          ApplicativeError[F, Throwable].raiseError {
            ValidationException("Download URLs can only be fetched for custom video sites")
          }
      }

  private def customVideoSiteHtmlDocument(uri: Uri, customVideoSite: CustomVideoSite): F[Document] =
    for {
      html <- customVideoSite match {
        case spaCustomVideoSite: CustomVideoSite.SpaCustomVideoSite =>
          spaSiteRenderer.render(uri, spaCustomVideoSite.readyCssSelectors)

        case _ => client.run(GET(uri)).use(_.as[String])
      }

      document <- Sync[F].catchNonFatal(Jsoup.parse(html))
    } yield document

  private def analyzeCustomVideoSite(uri: Uri, customVideoSite: CustomVideoSite): Selector[F, VideoAnalysisResult] =
    for {
      videoTitle <- customVideoSite.title[F]
      thumbnailUri <- customVideoSite.thumbnailUri[F]
      duration <- customVideoSite.duration[F]

      downloadUri <- customVideoSite match {
        case htmlVideoSite: HtmlCustomVideoSite => htmlVideoSite.downloadUri[F]
        case _ => Kleisli.liftF(downloadUri(uri))
      }

      _ <- Kleisli.liftF(logger.info[F](s"Download uri = $downloadUri for videoUri = $uri"))

      size <- Kleisli.liftF {
        client
          .run(HEAD(downloadUri))
          .use { response =>
            if (response.status.isSuccess)
              Http4sUtils.header[F, `Content-Length`].map(_.length).run(response)
            else
              ApplicativeError[F, Throwable].raiseError[Long] {
                ExternalServiceException(s"Failed ${response.status} response for HEAD $downloadUri")
              }
          }
      }
    } yield VideoAnalysisResult(uri, customVideoSite, videoTitle, duration, size, thumbnailUri)

  override def videoDurationFromPath(videoPath: String): F[FiniteDuration] =
    cliCommandRunner
      .run(
        List("ffprobe", "-i", videoPath, "-show_entries", "format=duration", "-v", "quiet", "-print_format", "csv=p=0")
      )
      .compile
      .string
      .flatMap { output =>
        output.toDoubleOption match {
          case None =>
            ApplicativeError[F, Throwable].raiseError {
              ValidationException(s"Unable to determine video duration for file at $videoPath")
            }

          case Some(seconds) =>
            Applicative[F].pure {
              FiniteDuration(math.floor(seconds).toLong, TimeUnit.SECONDS)
            }
        }
      }

  private def withTimeout[A](timeout: FiniteDuration)(run: F[A]): F[A] =
    Concurrent[F]
      .race[Unit, A](Sync[F].sleep(timeout), run)
      .flatMap {
        case Left(_) =>
          ApplicativeError[F, Throwable].raiseError[A] {
            ExternalServiceException(s"Timeout occurred after ${timeout.length} ${timeout.unit.toString.toLowerCase}")
          }

        case Right(value) => Applicative[F].pure(value)
      }

  /** Runs `run` under `timeout`, retrying up to `retries` more times after a retryable failure. */
  private def retryOnFailure[A](
    retries: Int,
    timeout: FiniteDuration,
    isRetryable: Throwable => Boolean,
    failureMessage: Throwable => String
  )(run: F[A]): F[A] =
    withTimeout(timeout)(run)
      .handleErrorWith { throwable =>
        if (retries < 1 || !isRetryable(throwable)) MonadError[F, Throwable].raiseError(throwable)
        else
          logger
            .warn[F](failureMessage(throwable))
            .productR(Sync[F].sleep(FiniteDuration(1, TimeUnit.SECONDS)))
            .productR(retryOnFailure(retries - 1, timeout, isRetryable, failureMessage)(run))
      }
}
