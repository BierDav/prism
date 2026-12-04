import { describe, expect, test } from "bun:test";
import { PrismError } from "../src/index.ts";
import { json, mockClient } from "./helpers.ts";

describe("prism.mail", () => {
  test("mail.search sends query parameters and returns MailItem[]", async () => {
    const { client, calls } = mockClient(() =>
      json({
        messages: [
          {
            id: "<m1@example.com>",
            account: "me@example.com",
            from: "Alice <alice@example.com>",
            to: "me@example.com",
            subject: "Hello",
            date: "2026-12-04T10:00:00Z",
            unseen: true,
          },
        ],
      }),
    );
    const since = new Date("2026-12-01T00:00:00Z");
    const items = await client.mail.search({
      from: "alice@example.com",
      unseen: true,
      since,
      limit: 5,
    });
    expect(items).toHaveLength(1);
    expect(items[0]?.id).toBe("<m1@example.com>");
    expect(calls[0]?.method).toBe("GET");
    expect(calls[0]?.url.pathname).toBe("/v1/mail/search");
    expect(calls[0]?.url.searchParams.get("from")).toBe("alice@example.com");
    expect(calls[0]?.url.searchParams.get("unseen")).toBe("true");
    expect(calls[0]?.url.searchParams.get("since")).toBe(String(Math.floor(since.getTime() / 1000)));
    expect(calls[0]?.url.searchParams.get("limit")).toBe("5");
  });

  test("mail.get inspects metadata headers, body, and attachments", async () => {
    const { client, calls } = mockClient(() =>
      json({
        message: {
          id: "<m1@example.com>",
          account: "me@example.com",
          from: "Alice <alice@example.com>",
          to: "me@example.com",
          cc: ["bob@example.com"],
          replyTo: "reply@example.com",
          inReplyTo: "<m0@example.com>",
          references: ["<m0@example.com>"],
          subject: "Report",
          date: "2026-12-04T10:00:00Z",
          unseen: true,
          headers: { "Message-ID": "<m1@example.com>", "List-Id": "team.example.com" },
          text: "Hello body",
          attachments: [{ filename: "a.pdf", contentType: "application/pdf", size: 42 }],
        },
      }),
    );
    const msg = await client.mail.get("<m1@example.com>", { account: "me@example.com" });
    expect(msg.cc).toEqual(["bob@example.com"]);
    expect(msg.headers["List-Id"]).toBe("team.example.com");
    expect(msg.attachments[0]?.filename).toBe("a.pdf");
    expect(calls[0]?.url.pathname).toBe("/v1/mail/messages/%3Cm1%40example.com%3E");
    expect(calls[0]?.url.searchParams.get("account")).toBe("me@example.com");
  });

  test("mail.send supports cc, bcc, html, and attachments", async () => {
    const { client, calls } = mockClient(() =>
      json({
        sent: {
          messageId: "<sent@example.com>",
          account: "me@example.com",
          to: ["alice@example.com"],
          cc: ["bob@example.com"],
          subject: "Update",
        },
      }),
    );
    const sent = await client.mail.send({
      to: "alice@example.com",
      cc: ["bob@example.com"],
      bcc: "secret@example.com",
      subject: "Update",
      text: "Hi",
      attachments: [{ filename: "f.txt", contentType: "text/plain", contentBase64: btoa("data") }],
    });
    expect(sent.messageId).toBe("<sent@example.com>");
    const body = calls[0]?.body as Record<string, unknown>;
    expect(body.to).toEqual(["alice@example.com"]);
    expect(body.cc).toEqual(["bob@example.com"]);
    expect(body.bcc).toEqual(["secret@example.com"]);
    expect(body.attachments).toHaveLength(1);
  });

  test("mail.reply populates In-Reply-To, References, Re: subject, and replyAll cc", async () => {
    let step = 0;
    const { client, calls } = mockClient(() => {
      step += 1;
      if (step === 1) {
        return json({
          message: {
            id: "<m1@example.com>",
            account: "me@example.com",
            from: "Alice <alice@example.com>",
            to: "me@example.com, carol@example.com",
            cc: ["bob@example.com"],
            references: ["<m0@example.com>"],
            subject: "Project sync",
            date: "2026-12-04T10:00:00Z",
            unseen: false,
            headers: {},
            text: "Original",
            attachments: [],
          },
        });
      }
      return json({
        sent: {
          messageId: "<m2@example.com>",
          account: "me@example.com",
          to: ["Alice <alice@example.com>"],
          cc: ["carol@example.com", "bob@example.com"],
          subject: "Re: Project sync",
          inReplyTo: "<m1@example.com>",
        },
      });
    });
    const sent = await client.mail.reply({
      messageId: "<m1@example.com>",
      replyAll: true,
      text: "Looks good!",
    });
    expect(sent.inReplyTo).toBe("<m1@example.com>");
    const sendBody = calls[1]?.body as Record<string, unknown>;
    expect(sendBody.subject).toBe("Re: Project sync");
    expect(sendBody.inReplyTo).toBe("<m1@example.com>");
    expect(sendBody.references).toEqual(["<m0@example.com>", "<m1@example.com>"]);
    expect(sendBody.cc).toEqual(["carol@example.com", "bob@example.com"]);
  });

  test("mail.send rejects empty body", async () => {
    const { client } = mockClient(() => json({}));
    await expect(client.mail.send({ to: "a@b.com", subject: "Hi" })).rejects.toBeInstanceOf(PrismError);
  });

  test("mail.send waits for owner approval and sends with approvalId", async () => {
    let step = 0;
    const { client, calls } = mockClient(() => {
      step += 1;
      if (step === 1) {
        return json({ approval: { approvalId: "mail:abc", state: "awaiting_approval" } }, 202);
      }
      if (step === 2) {
        return json({ approval: { approvalId: "mail:abc", state: "approved" } }, 200);
      }
      return json({
        sent: {
          messageId: "<approved@example.com>",
          account: "me@example.com",
          to: ["alice@example.com"],
          cc: [],
          subject: "Approved",
        },
      });
    });
    const sent = await client.mail.send({
      to: "alice@example.com",
      subject: "Approved",
      text: "Hello",
      approvalIntervalMs: 10,
    });
    expect(sent.messageId).toBe("<approved@example.com>");
    expect(calls).toHaveLength(3);
    expect((calls[2]?.body as Record<string, unknown>).approvalId).toBe("mail:abc");
  });

  test("mail.send throws approval_denied when owner declines", async () => {
    let step = 0;
    const { client } = mockClient(() => {
      step += 1;
      if (step === 1) return json({ approval: { approvalId: "mail:d1", state: "awaiting_approval" } }, 202);
      return json({ approval: { approvalId: "mail:d1", state: "declined" } }, 200);
    });
    try {
      await client.mail.send({ to: "a@b.com", subject: "No", text: "Hi", approvalIntervalMs: 10 });
      throw new Error("expected throw");
    } catch (err) {
      expect(err).toBeInstanceOf(PrismError);
      expect((err as PrismError).code).toBe("approval_denied");
    }
  });

  test("mail.send throws approval_expired when approval expires", async () => {
    let step = 0;
    const { client } = mockClient(() => {
      step += 1;
      if (step === 1) return json({ approval: { approvalId: "mail:e1", state: "awaiting_approval" } }, 202);
      return json({ approval: { approvalId: "mail:e1", state: "expired" } }, 200);
    });
    try {
      await client.mail.send({ to: "a@b.com", subject: "Old", text: "Hi", approvalIntervalMs: 10 });
      throw new Error("expected throw");
    } catch (err) {
      expect(err).toBeInstanceOf(PrismError);
      expect((err as PrismError).code).toBe("approval_expired");
    }
  });
});
