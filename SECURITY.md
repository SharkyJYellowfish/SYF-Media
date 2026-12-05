# Security Policy

SYF-Media accesses online station directories, audio streams, station websites,
and artwork services. Treat credentials, authenticated stream URLs, and any
future linked-service account data as sensitive.

## Credentials and Tokens

Do not:

- Commit passwords, API keys, access tokens, refresh tokens, or session cookies
  to Git.
- Paste credentials into public issues or discussions.
- Include credentials in screenshots, diagnostic logs, or example files.
- Share authenticated stream URLs containing private query parameters.

Use environment variables or local configuration files excluded from Git when
credentials are required. Use placeholders in documentation and examples.

## Diagnostics and Reports

Before sharing logs, screenshots, configuration files, or network captures,
review them for:

- Credentials and authentication headers.
- Private stream URLs or URL query parameters.
- Account identifiers.
- Local usernames, filesystem paths, IP addresses, and machine names.
- Listening history or other information you consider private.

The application redacts addresses in many diagnostic paths. Review shared
material yourself rather than assuming every sensitive value was removed.

## External Content

Station streams, metadata, websites, and images come from external services.
Their inclusion in a directory does not establish that they are trustworthy.

Keep the application, VLC runtime, and other installed dependencies updated.
Do not disable certificate validation or other security checks to make an
external source work.

## Reporting a Vulnerability

Report vulnerabilities privately using the repository's Security tab when
private vulnerability reporting is enabled.

Avoid publishing exploit details or sensitive diagnostic material in a public
issue before a maintainer has had an opportunity to investigate.