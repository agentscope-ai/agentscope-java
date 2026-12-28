---
title: "Use cases"
zh_link: /v2.0.4/zh/service/usecases
---

<Note>
This is preview documentation. The official release is not yet available.
</Note>

Connect Agent creation, application integration, Team collaboration, task feedback, and human acceptance through three complete business scenarios. Start with the path closest to your deployment model.

| Scenario | Team | Delivery |
| --- | --- | --- |
| [GitHub Issue to merged PR](/v2.0.4/en/service/cases/sdlc-team) | All Hosted: Leader, Developer, Reviewer, QA | Analysis, implementation, PR, CI, rework, approval, merge evidence |
| [Order fulfillment exceptions](/v2.0.4/en/service/cases/order-fulfillment) | All External: AgentScope business applications | Cross-system investigation, plan, approval, action, verification |
| [Customer needs to a proposal](/v2.0.4/en/service/cases/presales-team) | Managed first; extend with External and Hosted | Sourced proposal, PoC plan, review, mixed implementation |

## How to use these cases

Each case includes roles, prerequisites, steps, inputs, failure paths, and acceptance. Engineering provides Java starter files, checks, an Issue, and CI template. Fulfillment provides business fixtures and SDK integration fragments; implement or connect the business tools. Presales provides customer requirements and knowledge ready for Memory.

Complete [quickstart](/v2.0.4/en/service/first-session) and validate individual Agents before building a Team. GitHub commands create or change objects in an exercise repository, so configure identities and authorization scope first. Business and customer fixtures are fictional.

The Java fixture was validated before and after repair. Real GitHub, enterprise systems, models, and Team execution require acceptance in your environment. Inputs and expected results are not live execution records. Retain versions, inputs, Issue/Run/Invocation IDs, commits, and real artifacts for future regression checks.
