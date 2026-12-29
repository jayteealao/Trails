// The signing core lives in @warg/signed-links, shared with the archive-links
// function; these names stay importable from here for the dashboard routes.
export {
  resolveAndSignArchive,
  validateSignedUrlQuery,
  type ArchiveSigner,
  type ResolveAndSignResult,
  type SignedUrlResponseBody,
} from '@warg/signed-links';
