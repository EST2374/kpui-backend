#!/usr/bin/env bash
# Creates the backlog on GitHub: labels and milestones in kpui-backend, one issue per row of
# backlog/issues.tsv (in kpui-backend, or in kpui for the slices that are built there), and a
# comment on each kpui issue whose server side moves here. For the maintainer to run once the
# repository exists; agents do not run it.
#
# Issues follow kpui's style: a short body pointing to the roadmap section, which holds the
# goal, the design and the acceptance. Running it again skips issues whose title exists.
set -euo pipefail

backend="EST2374/kpui-backend"
ui="EST2374/kpui"
dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
roadmap_url="https://github.com/$backend/blob/main/docs/ROADMAP.md"

# The anchor GitHub gives the roadmap heading of an item ("### B1 · Accounts, ...").
anchor() {
  local key="$1" heading
  heading="$(grep -m1 "^### $key · " "$dir/docs/ROADMAP.md" | sed 's/^### //')"
  if [[ -z "$heading" ]]; then
    echo "open-decisions"
    return
  fi
  echo "$heading" | tr '[:upper:]' '[:lower:]' | sed 's/[^a-z0-9 -]//g; s/ /-/g'
}

echo "Labels"
while IFS=$'\t' read -r name color description; do
  [[ -z "$name" ]] && continue
  gh label create "$name" --repo "$backend" --color "$color" --description "$description" --force
done < "$dir/backlog/labels.tsv"

echo "Milestones"
existing_milestones="$(gh api "repos/$backend/milestones?state=all&per_page=100" --jq '.[].title')"
cut -f5 "$dir/backlog/issues.tsv" | tail -n +2 | grep -v '^ *$' | sort -u | while read -r milestone; do
  if ! grep -qxF "$milestone" <<< "$existing_milestones"; then
    gh api "repos/$backend/milestones" -f title="$milestone" > /dev/null
    echo "  created $milestone"
  fi
done

echo "Issues"
tail -n +2 "$dir/backlog/issues.tsv" | while IFS=$'\t' read -r repo key title labels milestone depends mirrors; do
  [[ -z "$repo" ]] && continue
  if gh issue list --repo "$repo" --state all --limit 500 --json title --jq '.[].title' | grep -qxF "$title"; then
    echo "  exists: $title"
    continue
  fi

  body="Roadmap: [kpui-backend ROADMAP.md, $key]($roadmap_url#$(anchor "$key"))"$'\n\n'
  body+="Depends on: $depends"$'\n'
  if [[ -n "$mirrors" ]]; then
    refs=""
    for n in ${mirrors//,/ }; do refs+="${refs:+, }$ui#$n"; done
    body+=$'\n'"Server side of $refs. The app's side stays in kpui."$'\n'
  fi
  if [[ "$repo" == "$ui" ]]; then
    body+=$'\n'"The app's side of a kpui-backend slice: the server part is tracked in $backend, this issue holds the client and the app."$'\n'
  fi
  body+=$'\n'"Goal, design and acceptance are in the roadmap section. When it lands, tick its checkbox there in the same pull request."

  args=(--repo "$repo" --title "$title" --body "$body" --label "$labels")
  # Milestones exist only in kpui-backend; a kpui row has a single space there, since bash's
  # `read` merges consecutive tabs and an empty field would shift the columns after it.
  if [[ "$repo" == "$backend" && -n "${milestone// }" ]]; then
    args+=(--milestone "$milestone")
  fi
  url="$(gh issue create "${args[@]}")"
  echo "  created $url"

  if [[ -n "$mirrors" ]]; then
    for n in ${mirrors//,/ }; do
      gh issue comment "$n" --repo "$ui" --body "The server side of this is tracked in $url (kpui-backend). This issue keeps the app's side."
    done
  fi
done
