# Gambit server — deploy on Render Free

This repo is the Gambit chess backend (guest + Google sign-in,
matchmaking, private challenges, server-validated moves).

**Deploy:** Render → New → Blueprint → select this repo.
`render.yaml` configures the free Docker web service, `/health`
health check, and an auto-generated `GAMBIT_SECRET`.

Full phone-friendly guide: `docs/RENDER_DEPLOY.md` in the Gambit
project. Free-tier notes: sleeps after ~15 min idle (first
connection wakes it, up to ~1 minute), server data resets on
sleep/redeploy, 750 free instance-hours/month.

Never commit or share `GAMBIT_SECRET` or Google client secrets —
set them only in Render's Environment settings.
