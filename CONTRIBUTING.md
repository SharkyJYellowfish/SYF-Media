# Contributing to SYF-Media

Thanks for your interest in contributing.

This guide explains how to propose work, prepare changes, and follow the
project's review and release workflow.

## Quick Start

1. Start from `dev-custom-ui` and create a focused feature branch.
2. Keep changes small, testable, and scoped to one coherent goal.
3. Build and test the affected components.
4. Open a pull request into `dev-custom-ui` with a summary and test notes.
5. Keep credentials, private account data, and machine-specific files out
   of contributions.

## License for Contributions

Contributions must use the same license as the project. Read the root
`LICENSE` file before submitting a pull request, patch, or other contribution.

Preserve existing copyright, license, and third-party attribution notices.

## Where Project Discussions Happen

Use these channels by purpose:

- **GitHub Issues:** bug reports, feature proposals, and actionable work.
- **GitHub Discussions, when enabled:** broader questions and design discussion.
- **Pull requests:** review of proposed implementation and documentation.

Record decisions affecting architecture, playback, navigation, privacy,
dependencies, or release behavior in GitHub so future contributors can
follow the reasoning.

Use the reporting guidance in `SECURITY.md` for security-sensitive reports.

## Branch Workflow

The current custom UI development line uses the following branches:

| Branch | Role |
|---|---|
| `master-custom-ui` | Tested release baseline. Receives changes through PRs from `dev-custom-ui`. |
| `dev-custom-ui` | Integration branch. Receives reviewed changes through PRs from feature branches. |
| Feature branches | Focused development branches created from `dev-custom-ui`. |

The workflow is:

1. Create a feature branch from the current `dev-custom-ui`.
2. Implement and document a focused change.
3. Build and run appropriate automated checks.
4. Perform relevant manual acceptance testing.
5. Commit and push the feature branch.
6. Open a PR from the feature branch into `dev-custom-ui`.
7. Promote accepted development work through a PR from `dev-custom-ui`
   into `master-custom-ui`.

Keep integration and release branches buildable.

Do not push implementation changes directly to `dev-custom-ui` or
`master-custom-ui`. Changes reach those branches through pull requests.

Branch creation, deletion, renaming, resetting, and changes to the default
branch require explicit maintainer direction.

### Feature Branch Decisions

Small fixes may be proposed directly as pull requests. Discuss larger
changes before implementation.

Changes requiring advance discussion include:

- Visual design and branding.
- Navigation or playback interaction changes.
- Playback lifecycle, retry, timeout, or concurrency changes.
- Provider integrations and authentication.
- Shared-code extraction and module boundaries.
- Protocol or public interface changes.
- New dependencies.
- Large refactors.
- Release and distribution changes.

Use clear branch names such as:

- `feature/station-search`
- `feature/country-navigation`
- `fix/playback-initialization`
- `docs/build-instructions`

Maintainers may request changes, split work, defer proposals, or decline
changes that do not fit the current scope or release plan.

## Project Structure

| Path | Responsibility |
|---|---|
| `desktop/SyfMedia.DesktopHost/` | Windows WPF host and desktop process integration. |
| `applet-desktop/` | Kotlin Compose desktop UI, playback, artwork, and directory integration. |
| `engine-core/` | Shared models, navigation, country data, and station-catalog state. |
| `engine-desktop/` | JSON protocol types and command processing. |
| `app/` | Android application module. |
| `docs/` | Project documentation. |

The working player is currently the Windows desktop implementation.
Android and custom in-car display work will be scoped separately.

Discuss shared-code extraction when a second implementation creates a
concrete need for it.

## Build and Test

Run commands from the repository root.

Build the WPF host:

```bash
dotnet build -c Debug desktop/SyfMedia.DesktopHost/SyfMedia.DesktopHost.csproj