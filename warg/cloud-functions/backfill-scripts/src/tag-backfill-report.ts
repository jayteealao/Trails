import type { DescriptionOutcome } from '@warg/user-triggers/dist/shared/tagging/description.js';
import type {
  ModelUsage,
  PlannedWrite,
  ProposalSummary,
  ScoreDecision,
  TagScore,
  TaggingOutcome,
} from '@warg/user-triggers/dist/shared/tagging/run.js';

/**
 * The report of a tag backfill: one row per article and per description, and
 * the totals the reader reads before `--apply` (outcomes, tags by origin, the
 * calibration of the bars against the reader's own tags, and the cost). Pure:
 * the script builds the rows, this module adds them up and renders them.
 */

/** TypeSafe Jev: dollars per million input tokens (output is free). An estimate, from the published price. */
export const JEV_USD_PER_M_INPUT = 0.042;
/** Gemini 3.5 Flash-Lite: dollars per million prompt tokens. An estimate, from the published price. */
export const GEMINI_USD_PER_M_INPUT = 0.3;
/** Gemini 3.5 Flash-Lite: dollars per million output tokens. An estimate, from the published price. */
export const GEMINI_USD_PER_M_OUTPUT = 2.5;
/** Characters per token, for a call whose reply carried no token count. */
export const CHARS_PER_TOKEN = 4;

export interface Tokens {
  jevInput: number;
  geminiPrompt: number;
  geminiOutput: number;
  /** Some of the counts were estimated from characters. */
  estimated: boolean;
}

export function tokensOf(usage: ModelUsage | undefined): Tokens {
  if (!usage) return { jevInput: 0, geminiPrompt: 0, geminiOutput: 0, estimated: false };
  const chars = usage.unmeasuredChars;
  const estimate = (n: number) => Math.ceil(n / CHARS_PER_TOKEN);
  return {
    jevInput: usage.jevInputTokens + estimate(chars.jevInput),
    geminiPrompt: usage.geminiPromptTokens + estimate(chars.geminiPrompt),
    geminiOutput: usage.geminiOutputTokens + estimate(chars.geminiOutput),
    estimated: chars.jevInput + chars.geminiPrompt + chars.geminiOutput > 0,
  };
}

export function costOf(tokens: Tokens): number {
  return (
    (tokens.jevInput * JEV_USD_PER_M_INPUT +
      tokens.geminiPrompt * GEMINI_USD_PER_M_INPUT +
      tokens.geminiOutput * GEMINI_USD_PER_M_OUTPUT) /
    1_000_000
  );
}

/** Why an article was not run at all. */
export type ArticleSkip = 'deleted' | 'unlinked' | 'already_tagged';

export interface ArticleRow {
  itemId: string;
  title: string;
  /** The run's outcome; `skipped` with `reason` an `ArticleSkip` when no run was made. */
  outcome: TaggingOutcome['outcome'];
  reason?: string;
  /** Whether a run was made for the article. */
  ran: boolean;
  /** The tags the reader had applied by hand before the run. */
  manualTags: string[];
  scores: TagScore[];
  /** The writes the run would make (dry run) or made (apply). */
  writes: PlannedWrite[];
  proposal?: ProposalSummary;
  /** Jev's answer to "is the text a web page?", when the run asked it. */
  isPage?: number;
  /** How many times the text was halved to fit the model's context. */
  textShrinks?: number;
  tokens: Tokens;
  costUsd: number;
}

/** The row of an article that was run. */
export function articleRow(input: {
  itemId: string;
  title: string;
  manualTags: readonly string[];
  outcome: TaggingOutcome;
}): ArticleRow {
  const { outcome } = input;
  const tokens = tokensOf(outcome.usage);
  return {
    itemId: input.itemId,
    title: input.title,
    outcome: outcome.outcome,
    ...(outcome.reason === undefined ? {} : { reason: outcome.reason }),
    ran: true,
    manualTags: [...input.manualTags],
    scores: outcome.scores,
    writes: outcome.writes,
    ...(outcome.proposal === undefined ? {} : { proposal: outcome.proposal }),
    ...(outcome.isPage === undefined ? {} : { isPage: outcome.isPage }),
    textShrinks: outcome.textShrinks,
    tokens,
    costUsd: costOf(tokens),
  };
}

/** The row of an article that was not run. */
export function skipRow(input: { itemId: string; title: string; manualTags: readonly string[]; skip: ArticleSkip }): ArticleRow {
  return {
    itemId: input.itemId,
    title: input.title,
    outcome: 'skipped',
    reason: input.skip,
    ran: false,
    manualTags: [...input.manualTags],
    scores: [],
    writes: [],
    tokens: tokensOf(undefined),
    costUsd: 0,
  };
}

export interface DescriptionRow {
  tag: string;
  outcome: DescriptionOutcome['outcome'];
  description?: string;
  tokens: Tokens;
  costUsd: number;
}

export function descriptionRow(tag: string, outcome: DescriptionOutcome): DescriptionRow {
  const tokens = tokensOf(outcome.usage);
  return {
    tag,
    outcome: outcome.outcome,
    ...(outcome.description === undefined ? {} : { description: outcome.description }),
    tokens,
    costUsd: costOf(tokens),
  };
}

export interface Bars {
  suggestThreshold: number;
  applyThreshold: number;
  newTagThreshold: number;
}

/** The probabilities that the reader's own (manual) tags got, bucketed at the bars. */
export interface Calibration {
  /** Manual tags that were scored. */
  scored: number;
  buckets: { belowSuggest: number; suggestToApply: number; applyToNew: number; atOrAboveNew: number };
  /** The share of scored manual tags at or above each bar (0 when none was scored). */
  shareAtOrAbove: { suggest: number; apply: number; newTag: number };
}

type DecisionCounts = Record<ScoreDecision, number>;

const noDecisions = (): DecisionCounts => ({ applied: 0, suggested: 0, unchanged: 0, tombstoned: 0, kept: 0, below_bar: 0 });

export interface Summary {
  articles: number;
  /** Articles that were run (not skipped before a run). */
  articlesRun: number;
  outcomes: Record<string, number>;
  reasons: Record<string, number>;
  /** Tags by origin: the reader's manual tags, the run's own decisions, and Gemini proposals. */
  origins: {
    manual: number;
    auto: DecisionCounts;
    gemini: Record<ProposalSummary['outcome'], number>;
  };
  perTag: Record<string, DecisionCounts & { manual: number }>;
  calibration: Calibration;
  descriptions: Record<string, number>;
  tokens: Tokens;
  costUsd: { articles: number; descriptions: number; total: number; perRunArticle: number };
  /** Under `--limit`: the article cost scaled to every article of the library. */
  projection?: { articlesInLibrary: number; costUsd: number };
}

function increment(record: Record<string, number>, key: string): void {
  record[key] = (record[key] ?? 0) + 1;
}

function addTokens(a: Tokens, b: Tokens): Tokens {
  return {
    jevInput: a.jevInput + b.jevInput,
    geminiPrompt: a.geminiPrompt + b.geminiPrompt,
    geminiOutput: a.geminiOutput + b.geminiOutput,
    estimated: a.estimated || b.estimated,
  };
}

function calibrate(rows: readonly ArticleRow[], bars: Bars): Calibration {
  const buckets = { belowSuggest: 0, suggestToApply: 0, applyToNew: 0, atOrAboveNew: 0 };
  let scored = 0;
  for (const row of rows) {
    const manual = new Set(row.manualTags);
    for (const score of row.scores) {
      if (!manual.has(score.tag) || score.probability === undefined) continue;
      scored++;
      const p = score.probability;
      if (p < bars.suggestThreshold) buckets.belowSuggest++;
      else if (p < bars.applyThreshold) buckets.suggestToApply++;
      else if (p < bars.newTagThreshold) buckets.applyToNew++;
      else buckets.atOrAboveNew++;
    }
  }
  const share = (n: number) => (scored === 0 ? 0 : n / scored);
  return {
    scored,
    buckets,
    shareAtOrAbove: {
      suggest: share(buckets.suggestToApply + buckets.applyToNew + buckets.atOrAboveNew),
      apply: share(buckets.applyToNew + buckets.atOrAboveNew),
      newTag: share(buckets.atOrAboveNew),
    },
  };
}

/**
 * The totals of a backfill. `articlesInLibrary` is given when the run was
 * limited, so the article cost is projected to the whole library at the mean
 * cost of an article that was run.
 */
export function summarize(input: {
  rows: readonly ArticleRow[];
  descriptions: readonly DescriptionRow[];
  bars: Bars;
  articlesInLibrary?: number;
}): Summary {
  const { rows, descriptions, bars } = input;
  const outcomes: Record<string, number> = {};
  const reasons: Record<string, number> = {};
  const auto = noDecisions();
  const gemini = { written: 0, below_bar: 0, duplicate: 0, rejected: 0 };
  // No prototype, so a tag named `constructor` or `__proto__` gets its own counter.
  const perTag: Summary['perTag'] = Object.create(null) as Summary['perTag'];
  const tagCounts = (tag: string) => (perTag[tag] ??= { ...noDecisions(), manual: 0 });
  let manual = 0;
  let tokens = tokensOf(undefined);
  let articleCost = 0;
  let articlesRun = 0;

  for (const row of rows) {
    increment(outcomes, row.outcome);
    if (row.reason !== undefined) increment(reasons, row.reason);
    if (row.ran) articlesRun++;
    manual += row.manualTags.length;
    for (const tag of row.manualTags) tagCounts(tag).manual++;
    for (const score of row.scores) {
      auto[score.decision]++;
      tagCounts(score.tag)[score.decision]++;
    }
    if (row.proposal) gemini[row.proposal.outcome]++;
    tokens = addTokens(tokens, row.tokens);
    articleCost += row.costUsd;
  }

  const descriptionCounts: Record<string, number> = {};
  let descriptionCost = 0;
  for (const row of descriptions) {
    increment(descriptionCounts, row.outcome);
    tokens = addTokens(tokens, row.tokens);
    descriptionCost += row.costUsd;
  }

  const perRunArticle = articlesRun === 0 ? 0 : articleCost / articlesRun;
  const summary: Summary = {
    articles: rows.length,
    articlesRun,
    outcomes,
    reasons,
    origins: { manual, auto, gemini },
    perTag,
    calibration: calibrate(rows, bars),
    descriptions: descriptionCounts,
    tokens,
    costUsd: { articles: articleCost, descriptions: descriptionCost, total: articleCost + descriptionCost, perRunArticle },
  };
  if (input.articlesInLibrary !== undefined) {
    summary.projection = { articlesInLibrary: input.articlesInLibrary, costUsd: perRunArticle * input.articlesInLibrary };
  }
  return summary;
}

export interface TagBackfillReport {
  mode: 'dry-run' | 'apply';
  /** The reader, as a label of their uid. */
  user: string;
  at: string;
  /** The bars and models the run used. */
  config: Bars & { model: string; geminiModel: string };
  summary: Summary;
  descriptions: DescriptionRow[];
  rows: ArticleRow[];
}

const usd = (n: number) => `$${n.toFixed(4)}`;
const pct = (n: number) => `${(n * 100).toFixed(0)}%`;

/** A Markdown table cell: no pipe or line break of the content breaks the table. */
function cell(text: string): string {
  return text.replace(/\|/g, '\\|').replace(/\r?\n/g, ' ');
}

function scoreText(score: TagScore): string {
  const p = score.probability === undefined ? '–' : score.probability.toFixed(2);
  return `${score.tag} ${p} ${score.decision}`;
}

function writeText(write: PlannedWrite): string {
  return write.kind === 'tag' ? `${write.doc.tag}: ${write.doc.state} (${write.doc.origin})` : `vocabulary ${write.name}: ${write.doc.state}`;
}

/** The report as Markdown, for the reader to review. */
export function renderMarkdown(report: TagBackfillReport): string {
  const { summary, config } = report;
  const lines: string[] = [];
  const counts = (record: Record<string, number>) =>
    Object.entries(record)
      .sort(([a], [b]) => a.localeCompare(b))
      .map(([key, n]) => `${key} ${n}`)
      .join(', ') || 'none';

  lines.push(`# Tag backfill (${report.mode})`, '');
  lines.push(`- Reader: ${report.user}`, `- At: ${report.at}`);
  lines.push(
    `- Bars: suggest ${config.suggestThreshold}, apply ${config.applyThreshold}, new tag ${config.newTagThreshold}; models ${config.model}, ${config.geminiModel}`
  );
  lines.push(`- Articles: ${summary.articles} (${summary.articlesRun} run)`, '');

  lines.push('## Outcomes', '', `- Outcomes: ${counts(summary.outcomes)}`, `- Reasons: ${counts(summary.reasons)}`, '');

  const { auto, gemini } = summary.origins;
  lines.push('## Tags by origin', '');
  lines.push(`- Manual (already on the articles): ${summary.origins.manual}`);
  lines.push(
    `- Auto: applied ${auto.applied}, suggested ${auto.suggested}, unchanged suggestion ${auto.unchanged}, tombstone respected ${auto.tombstoned}, kept ${auto.kept}, below the bar ${auto.below_bar}`
  );
  lines.push(
    `- Gemini proposals: written ${gemini.written}, below the bar ${gemini.below_bar}, duplicate ${gemini.duplicate}, rejected ${gemini.rejected}`,
    ''
  );

  const { calibration } = summary;
  lines.push('## Calibration against your own tags', '');
  lines.push(`Your manual tags that were scored: ${calibration.scored}.`, '');
  lines.push('| Probability | Tags |', '|---|---|');
  lines.push(`| below ${config.suggestThreshold} | ${calibration.buckets.belowSuggest} |`);
  lines.push(`| ${config.suggestThreshold} to ${config.applyThreshold} | ${calibration.buckets.suggestToApply} |`);
  lines.push(`| ${config.applyThreshold} to ${config.newTagThreshold} | ${calibration.buckets.applyToNew} |`);
  lines.push(`| ${config.newTagThreshold} and above | ${calibration.buckets.atOrAboveNew} |`, '');
  lines.push(
    `At or above the suggest bar: ${pct(calibration.shareAtOrAbove.suggest)}; the apply bar: ${pct(calibration.shareAtOrAbove.apply)}; the new-tag bar: ${pct(calibration.shareAtOrAbove.newTag)}.`,
    ''
  );

  lines.push('## Cost (estimate)', '');
  lines.push(
    `- Tokens: Jev input ${summary.tokens.jevInput}, Gemini prompt ${summary.tokens.geminiPrompt}, Gemini output ${summary.tokens.geminiOutput}${summary.tokens.estimated ? ' (some estimated from characters)' : ''}`
  );
  lines.push(
    `- Cost: articles ${usd(summary.costUsd.articles)}, descriptions ${usd(summary.costUsd.descriptions)}, total ${usd(summary.costUsd.total)}; ${usd(summary.costUsd.perRunArticle)} per article run`
  );
  if (summary.projection) {
    lines.push(`- Projected to all ${summary.projection.articlesInLibrary} articles: ${usd(summary.projection.costUsd)}`);
  }
  lines.push(`- Descriptions: ${counts(summary.descriptions)}`, '');

  if (report.descriptions.length > 0) {
    lines.push('## Descriptions', '', '| Tag | Outcome | Description |', '|---|---|---|');
    for (const row of report.descriptions) lines.push(`| ${cell(row.tag)} | ${row.outcome} | ${cell(row.description ?? '')} |`);
    lines.push('');
  }

  lines.push('## Per tag', '', '| Tag | Manual | Applied | Suggested | Unchanged | Tombstone | Kept | Below |', '|---|---|---|---|---|---|---|---|');
  for (const [tag, c] of Object.entries(summary.perTag).sort(([a], [b]) => a.localeCompare(b))) {
    lines.push(`| ${cell(tag)} | ${c.manual} | ${c.applied} | ${c.suggested} | ${c.unchanged} | ${c.tombstoned} | ${c.kept} | ${c.below_bar} |`);
  }
  lines.push('');

  const writesHeading = report.mode === 'apply' ? 'Wrote' : 'Would write';
  lines.push('## Per article', '', `| Article | Outcome | Scores | ${writesHeading} | Proposal | Cost |`, '|---|---|---|---|---|---|');
  for (const row of report.rows) {
    const outcome = row.reason === undefined ? row.outcome : `${row.outcome}: ${row.reason}`;
    const proposal = row.proposal
      ? `${row.proposal.name ?? '–'} ${row.proposal.probability?.toFixed(2) ?? '–'} ${row.proposal.outcome}`
      : '';
    lines.push(
      `| ${cell(row.title || row.itemId)} | ${outcome} | ${cell(row.scores.map(scoreText).join('; '))} | ${cell(row.writes.map(writeText).join('; '))} | ${cell(proposal)} | ${usd(row.costUsd)} |`
    );
  }
  return `${lines.join('\n')}\n`;
}
