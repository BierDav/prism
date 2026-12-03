// The SDK's structured docs registry: concept topics plus the entries
// generated from the source. Searches return compact hits; `get` returns the
// full entry, so an agent only loads the topics it needs.

import type { DocEntry, DocHit } from "../types.ts";
import { GENERATED_DOCS } from "./signatures.generated.ts";
import { CONCEPT_DOCS } from "./topics.ts";

export const LOCAL_DOCS: readonly DocEntry[] = [...CONCEPT_DOCS, ...GENERATED_DOCS];

const BY_TOPIC = new Map(LOCAL_DOCS.map((d) => [d.topic.toLowerCase(), d]));

const words = (text: string): string[] => text.toLowerCase().match(/[a-z0-9]+/g) ?? [];

/** Field weights: a hit on the topic name counts most, one in the body least. */
const WEIGHTS: [keyof DocEntry, number][] = [
  ["topic", 4],
  ["title", 3],
  ["summary", 2],
  ["signature", 1],
  ["body", 1],
];

function score(entry: DocEntry, terms: string[]): number {
  let total = 0;
  for (const term of terms) {
    let best = 0;
    for (const [field, weight] of WEIGHTS) {
      const value = entry[field];
      if (typeof value !== "string") continue;
      const fieldWords = words(value);
      if (fieldWords.includes(term)) best = Math.max(best, weight);
      else if (term.length >= 3 && fieldWords.some((w) => w.startsWith(term))) best = Math.max(best, weight / 2);
    }
    total += best;
  }
  return total;
}

export function toHit(entry: DocEntry): DocHit {
  const { topic, title, summary, signature, source } = entry;
  return signature === undefined ? { topic, title, summary, source } : { topic, title, summary, signature, source };
}

/** Ranks the local docs for a free-text query; an exact topic name ranks first. */
export function searchLocalDocs(query: string): DocHit[] {
  const exact = BY_TOPIC.get(query.trim().toLowerCase());
  const terms = [...new Set(words(query))];
  const ranked = LOCAL_DOCS.map((entry) => ({ entry, score: entry === exact ? Infinity : score(entry, terms) }))
    .filter((r) => r.score > 0)
    .sort((a, b) => b.score - a.score || a.entry.topic.localeCompare(b.entry.topic));
  return ranked.map((r) => toHit(r.entry));
}

/** One local topic (case-insensitive), or undefined when the SDK does not document it. */
export function getLocalDoc(topic: string): DocEntry | undefined {
  const entry = BY_TOPIC.get(topic.trim().toLowerCase());
  return entry && structuredClone(entry);
}
