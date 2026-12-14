# AGENTS.md

給在這個 repo 工作或審 PR 的 AI(Codex、Claude)看的說明。

<!-- ai-workflow:review-rules:begin (自動同步自「AI 共用規則」;不要在這裡改) -->
## Code Review Rules

GitHub 上審 PR 時:

- 只標嚴重的問題(P0、P1)。
- 一定要檢查:有沒有替換問題;有沒有讓原本的功能消失;有沒有用 mock、寫死的值或吞掉錯誤讓驗收通過;一個 PR 是不是只做一件事;有沒有改 CI 設定或驗收測試(有就標出來)。
<!-- ai-workflow:review-rules:end -->
