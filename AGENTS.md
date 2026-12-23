<!-- sdlc:wf-rules v3 START - managed by sdlc-workflow; edit outside this fence -->
## Working in this repo (sdlc-workflow)

- `/wf` is the lifecycle entry point. Workflow artifacts live under `.ai/`; treat rendered or
  generated output as read-only — regenerate, don't hand-edit.
- Ground facts in real source instead of guessing: reach for **study-sources** before asserting
  how a library, framework, SDK, or API actually behaves.
- Durable per-workflow constraints (vetoes, preferences) go in `.ai/workflows/<slug>/decisions.yaml`
  as `steer` entries by the person. A steer or an answer that the person picked in the question tool is
  recorded with `decide add --by person` and the question as asked (`wf_decide` on Claude); one typed in the
  chat goes through `wf_person` in the main session. A rule for every workflow of the project is a project
  rule, written only by `rule add` (`wf_person` on Claude) on the person's words.
<!-- sdlc:wf-rules v3 END -->
