---
schema: sdlc/v1
type: design-current
updated-at: "2026-10-22T15:10:00Z"
design-system: "none"
---

# Current design

## Surfaces

| Surface | Path | Last changed by (slug) | Newest board | Drift from the system |
|---|---|---|---|---|
| Login | android/.../screens/auth/AuthScreen.kt | — | — | uses CSS.gg icons |
| Article list | android/.../screens/articleList/ArticleListScreen.kt | — | — | none known |
| Article detail | android/.../screens/articleDetail/ArticleDetailScreen.kt | reader-text-pipeline | — (no frozen board) | uses CSS.gg icons |
| Article search | android/.../screens/articleSearch/ArticleSearchScreen.kt | — | — | none known |
| Settings | android/.../screens/settings/SettingsScreen.kt | — | — | none known |
| Logout confirmation dialog | android/.../screens/settings/LogoutConfirmationDialog.kt | — | — | uses CSS.gg icons |
| Tag management sheet | android/.../screens/tagManagement/TagManagementScreen.kt | — | — | none known |
| Article dialog | android/.../screens/articleList/components/ArticleDialog.kt | — | — | raw Dialog + Card; four stub buttons |
| Share-target save dialog | android/.../IntentActivity.kt | — | — | raw Dialog + Card |
| Warg dashboard | warg/pages/dashboard | — | — | separate dark palette |

## System in code
Material 3 colour schemes in `screens/theme/Theme.kt` (light and dark), Piazzolla and Norican fonts in `Type.kt`, no shape or spacing tokens.

## Design debt
- Hard-coded colours: `Type.kt:66` `Color.Gray`, `ArticleThumbnail.kt:36`, `TasselIcon.kt:25,53`. Created by: before the record. Paid by: —
- Inconsistent dialogs: `ArticleDialog` and the share-target dialog use raw `Dialog` + Card, not the Material 3 alert dialog. Paid by: —
- Three icon sets mixed. Paid by: —
- No shape or spacing tokens. Paid by: —
- Dark mode ignores the system setting; dynamic colour is off although the README promises Material You. Paid by: —
