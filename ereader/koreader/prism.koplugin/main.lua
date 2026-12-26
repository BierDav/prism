--[[--
Prism on the e-reader: the owner's inbox in KOReader (Tools → Prism).

It reads and acts through prism-ereader on loopback (prismclient.lua), which
answers from the device's own replica of Prism's database: agents'
questions, alerts with their fix, agents with their latest steps, a
follow-up or a stop, a new agent, the machines, and the approvals waiting,
which only the phone and the Macs can answer (they need the hardware key
behind the owner's fingerprint). docs/ereader.md.

Everything the API returns is untrusted text and shown as plain text.
--]]

local ButtonDialog = require("ui/widget/buttondialog")
local ConfirmBox = require("ui/widget/confirmbox")
local InfoMessage = require("ui/widget/infomessage")
local InputDialog = require("ui/widget/inputdialog")
local Menu = require("ui/widget/menu")
local TextViewer = require("ui/widget/textviewer")
local UIManager = require("ui/uimanager")
local WidgetContainer = require("ui/widget/container/widgetcontainer")
local _ = require("gettext")
local T = require("ffi/util").template
local PrismClient = require("prismclient")

local value = PrismClient.value
local segment = PrismClient.segment

local Prism = WidgetContainer:extend{
    name = "prism",
    is_doc_only = false,
}

local device = require("prismdevice")

local function severity(text)
    if device then
        local rank = device.prism_severity(text)
        if rank >= 0 then return rank end
    end
    return text == "critical" and 0 or text == "info" and 2 or 1
end

local function when(t)
    t = value(t)
    if type(t) ~= "number" or t <= 0 then return "" end
    return os.date("%d.%m. %H:%M", t)
end

local function percent(share)
    share = value(share)
    if type(share) ~= "number" then return "–" end
    if device then
        local n = device.prism_percent(share)
        if n >= 0 then return tostring(n) .. "%" end
    end
    return string.format("%d%%", math.floor(share * 100 + 0.5))
end

local function str(v)
    v = value(v)
    if v == nil then return "" end
    return tostring(v)
end

local function add(lines, label, text)
    text = str(text)
    if text ~= "" then
        table.insert(lines, label and (label .. ": " .. text) or text)
    end
end

function Prism:init()
    self.client = PrismClient:new{}
    self.ui.menu:registerToMainMenu(self)
    if device then
        UIManager:scheduleIn(5, function() device.prism_worked() end)
    end
end

function Prism:addToMainMenu(menu_items)
    menu_items.prism = {
        text = _("Prism"),
        sorting_hint = "tools",
        callback = function() self:showHome() end,
    }
end

-- Plumbing ---------------------------------------------------------------

--- Runs `fn` (a blocking call to prism-ereader) behind a message, so the
--- e-ink screen says something is happening.
function Prism:busy(text, fn)
    local message = InfoMessage:new{ text = text }
    UIManager:show(message)
    UIManager:forceRePaint()
    local data, err, status = fn()
    UIManager:close(message)
    return data, err, status
end

function Prism:fetch(path)
    return self:busy(_("Reading Prism…"), function() return self.client:get(path) end)
end

function Prism:notice(text)
    UIManager:show(InfoMessage:new{ text = text })
end

function Prism:failed(err)
    self:notice(T(_("Prism: %1"), err))
end

--- What an action's answer means for the owner.
function Prism:done(data, err, ok_text)
    if not data then
        self:failed(err)
        return false
    end
    if data.pending then
        self:notice(_("Queued: Prism sends it as soon as it reaches the workers."))
    else
        self:notice(ok_text)
    end
    return true
end

--- A full-screen list whose first entry refreshes it.
function Prism:showList(title, build)
    local menu
    local function items()
        local list = build() or {}
        table.insert(list, 1, {
            text = _("↻ Refresh"),
            callback = function() menu:switchItemTable(title, items()) end,
        })
        return list
    end
    menu = Menu:new{
        title = title,
        item_table = items(),
        covers_fullscreen = true,
        is_borderless = true,
        is_popout = false,
    }
    UIManager:show(menu)
    return menu
end

function Prism:showText(title, text, buttons)
    local viewer
    local rows = {}
    for __, row in ipairs(buttons or {}) do
        local out = {}
        for __, button in ipairs(row) do
            table.insert(out, {
                text = button.text,
                callback = function()
                    UIManager:close(viewer)
                    button.callback()
                end,
            })
        end
        table.insert(rows, out)
    end
    viewer = TextViewer:new{
        title = title,
        text = text,
        buttons_table = #rows > 0 and rows or nil,
        add_default_buttons = true,
    }
    UIManager:show(viewer)
end

--- Asks for text, then calls `send(text)` with it trimmed and not empty.
function Prism:askText(title, hint, send)
    local dialog
    dialog = InputDialog:new{
        title = title,
        input_hint = hint,
        allow_newline = true,
        buttons = {{
            {
                text = _("Cancel"),
                id = "close",
                callback = function() UIManager:close(dialog) end,
            },
            {
                text = _("Send"),
                is_enter_default = true,
                callback = function()
                    local text = (dialog:getInputText() or ""):gsub("^%s+", ""):gsub("%s+$", "")
                    if text == "" then return end
                    UIManager:close(dialog)
                    send(text)
                end,
            },
        }},
    }
    UIManager:show(dialog)
    dialog:onShowKeyboard()
end

function Prism:confirm(text, ok_text, action)
    UIManager:show(ConfirmBox:new{
        text = text,
        ok_text = ok_text,
        ok_callback = action,
    })
end

-- Home -------------------------------------------------------------------

function Prism:showHome()
    self:showList(_("Prism"), function()
        local counts = self:busy(_("Reading Prism…"), function()
            local c = {}
            for key, path in pairs{
                questions = "/v1/questions",
                alerts = "/v1/alerts",
                agents = "/v1/agents",
                approvals = "/v1/approvals",
            } do
                local data, err = self.client:get(path)
                if not data then
                    c.error = err
                    return c
                end
                c[key] = #(value(data[key]) or {})
            end
            return c
        end)
        local function count(n) return n and tostring(n) or "" end
        local items = {}
        if counts.error then
            table.insert(items, { text = T(_("Prism: %1"), counts.error), select_enabled = false })
        end
        table.insert(items, { text = _("Questions"), mandatory = count(counts.questions), callback = function() self:showQuestions() end })
        table.insert(items, { text = _("Alerts"), mandatory = count(counts.alerts), callback = function() self:showAlerts() end })
        table.insert(items, { text = _("Agents"), mandatory = count(counts.agents), callback = function() self:showAgents() end })
        table.insert(items, { text = _("Approvals"), mandatory = count(counts.approvals), callback = function() self:showApprovals() end })
        table.insert(items, { text = _("Machines"), callback = function() self:showMachines() end })
        table.insert(items, { text = _("New agent…"), callback = function() self:newAgent() end })
        return items
    end)
end

-- Questions --------------------------------------------------------------

function Prism:showQuestions(agent_id)
    self:showList(_("Questions"), function()
        local data, err = self:fetch("/v1/questions")
        if not data then
            self:failed(err)
            return {}
        end
        local items = {}
        for __, request in ipairs(value(data.questions) or {}) do
            if not agent_id or str(request.agentId) == agent_id or str(request.threadId) == agent_id then
                table.insert(items, {
                    text = str(request.title) ~= "" and str(request.title) or _("An agent asks"),
                    mandatory = str(request.host),
                    callback = function() self:answer(request) end,
                })
            end
        end
        if #items == 0 then
            table.insert(items, { text = _("No questions waiting."), select_enabled = false })
        end
        return items
    end)
end

--- Asks the request's questions one after another, then sends the answers.
function Prism:answer(request)
    local answers = {}
    local questions = value(request.questions) or {}
    local i = 0
    local function next_question()
        i = i + 1
        local question = questions[i]
        if not question then
            local data, err, status = self:busy(_("Sending the answer…"), function()
                return self.client:post("/v1/questions/" .. segment(request.id) .. "/answer", { answers = answers })
            end)
            if status == 404 then
                self:notice(_("This question was answered or closed elsewhere."))
                return
            end
            self:done(data, err, _("Answered."))
            return
        end
        self:askQuestion(request, question, function(answer)
            answers[str(question.id)] = answer
            next_question()
        end)
    end
    next_question()
end

function Prism:askQuestion(request, question, answered)
    local options = value(question.options) or {}
    local lines = {}
    add(lines, nil, request.title)
    add(lines, nil, question.header)
    add(lines, nil, question.question)
    for n, option in ipairs(options) do
        local line = n .. ". " .. str(option.label)
        if str(option.description) ~= "" then line = line .. " — " .. str(option.description) end
        table.insert(lines, line)
    end
    local prompt = table.concat(lines, "\n")

    local function free_text()
        self:askText(str(question.question), _("Your answer"), answered)
    end
    if #options == 0 then
        free_text()
        return
    end
    if value(question.multiSelect) then
        self:pickSeveral(prompt, options, answered, free_text)
        return
    end

    local dialog
    local buttons = {}
    for __, option in ipairs(options) do
        table.insert(buttons, {{
            text = str(option.label),
            callback = function()
                UIManager:close(dialog)
                answered(str(option.label))
            end,
        }})
    end
    table.insert(buttons, {
        { text = _("Cancel"), callback = function() UIManager:close(dialog) end },
        { text = _("Other…"), callback = function() UIManager:close(dialog); free_text() end },
    })
    dialog = ButtonDialog:new{ title = prompt, title_align = "left", buttons = buttons }
    UIManager:show(dialog)
end

--- A multi-select question: tap options to tick them, then Done.
function Prism:pickSeveral(prompt, options, answered, free_text)
    local chosen = {}
    local menu
    local function items()
        local list = { { text = prompt, select_enabled = false } }
        for __, option in ipairs(options) do
            local label = str(option.label)
            table.insert(list, {
                text = (chosen[label] and "☑ " or "☐ ") .. label,
                callback = function()
                    chosen[label] = not chosen[label] or nil
                    menu:switchItemTable(nil, items())
                end,
            })
        end
        table.insert(list, { text = _("Other…"), callback = function() UIManager:close(menu); free_text() end })
        table.insert(list, {
            text = _("Done"),
            callback = function()
                local picked = {}
                for __, option in ipairs(options) do
                    if chosen[str(option.label)] then table.insert(picked, str(option.label)) end
                end
                if #picked == 0 then return end
                UIManager:close(menu)
                answered(picked)
            end,
        })
        return list
    end
    menu = Menu:new{
        title = _("Pick one or more"),
        item_table = items(),
        covers_fullscreen = true,
        is_borderless = true,
        is_popout = false,
    }
    UIManager:show(menu)
end

-- Alerts -----------------------------------------------------------------

function Prism:showAlerts()
    self:showList(_("Alerts"), function()
        local data, err = self:fetch("/v1/alerts?state=open")
        if not data then
            self:failed(err)
            return {}
        end
        local alerts = value(data.alerts) or {}
        table.sort(alerts, function(a, b)
            local sa = severity(str(a.severity))
            local sb = severity(str(b.severity))
            if sa ~= sb then return sa < sb end
            return (value(a.startsAt) or 0) > (value(b.startsAt) or 0)
        end)
        local items = {}
        for __, alert in ipairs(alerts) do
            table.insert(items, {
                text = T("[%1] %2", str(alert.severity), str(alert.name)),
                mandatory = str(alert.host) ~= "" and str(alert.host) or _("cluster"),
                callback = function() self:showAlert(alert) end,
            })
        end
        if #items == 0 then
            table.insert(items, { text = _("No open alerts."), select_enabled = false })
        end
        return items
    end)
end

function Prism:showAlert(alert)
    local lines = {}
    add(lines, nil, T("#%1 %2 (%3)", str(alert.id), str(alert.name), str(alert.severity)))
    add(lines, _("Machine"), str(alert.host) ~= "" and alert.host or _("cluster"))
    add(lines, _("Since"), when(alert.startsAt))
    add(lines, nil, alert.brief)
    add(lines, nil, alert.summary)
    add(lines, nil, alert.description)
    add(lines, _("Command"), alert.command)
    if str(alert.output) ~= "" then
        table.insert(lines, "")
        table.insert(lines, str(alert.output))
    end
    local agents = value(alert.agents) or {}
    if #agents > 0 then
        table.insert(lines, "")
        table.insert(lines, _("Agents:"))
        for __, agent in ipairs(agents) do
            table.insert(lines, T("· [%1] %2", str(agent.state), str(agent.title)))
        end
    end
    local path = "/v1/alerts/" .. segment(alert.id) .. "/fix"
    self:showText(str(alert.name), table.concat(lines, "\n"), {{
        {
            text = _("Fix"),
            callback = function()
                self:confirm(_("Start an agent that investigates this alert and fixes it where appropriate?"), _("Fix"), function()
                    local data, err = self:busy(_("Starting an agent…"), function() return self.client:post(path) end)
                    self:done(data, err, _("An agent is on it."))
                end)
            end,
        },
        {
            text = _("Instruct…"),
            callback = function()
                self:askText(_("What should the agent do about it?"), _("Instruction"), function(text)
                    local data, err = self:busy(_("Starting an agent…"), function()
                        return self.client:post(path, { instruction = text })
                    end)
                    self:done(data, err, _("An agent is on it."))
                end)
            end,
        },
    }})
end

-- Agents -----------------------------------------------------------------

function Prism:showAgents()
    self:showList(_("Agents"), function()
        local data, err = self:fetch("/v1/agents?state=recent")
        if not data then
            self:failed(err)
            return {}
        end
        local items = {}
        for __, agent in ipairs(value(data.agents) or {}) do
            local state = str(agent.state)
            if value(agent.questionPending) then state = "asks" end
            table.insert(items, {
                text = T("[%1] %2", state, str(agent.title) ~= "" and str(agent.title) or str(agent.id)),
                mandatory = str(agent.target),
                callback = function() self:showAgent(str(agent.id)) end,
            })
        end
        if #items == 0 then
            table.insert(items, { text = _("No agents in the last week."), select_enabled = false })
        end
        return items
    end)
end

function Prism:showAgent(id)
    local base = "/v1/agents/" .. segment(id)
    local data, err = self:busy(_("Asking the agent's T3…"), function() return self.client:get(base .. "/activity") end)
    local agent
    local lines = {}
    if data then
        agent = value(data.agent) or {}
        add(lines, nil, agent.title)
        add(lines, _("State"), agent.state)
        add(lines, _("Machine"), agent.target)
        add(lines, _("Updated"), when(agent.updatedAt))
        for __, item in ipairs(value(data.items) or {}) do
            table.insert(lines, "")
            local head = T("— %1 (%2)", str(item.type), str(item.status))
            if str(item.title) ~= "" then head = head .. ": " .. str(item.title) end
            table.insert(lines, head)
            add(lines, nil, item.text)
        end
    else
        -- T3 doesn't answer: what the replica knows.
        agent = self.client:get(base) or {}
        add(lines, nil, T(_("The agent's T3 doesn't answer: %1"), err))
        add(lines, nil, agent.title)
        add(lines, _("State"), agent.state)
        if str(agent.lastMessage) ~= "" then
            table.insert(lines, "")
            table.insert(lines, str(agent.lastMessage))
        end
    end

    local buttons = {
        {
            text = _("Reply…"),
            callback = function()
                self:askText(_("Message to the agent"), _("It starts a new turn, or steers the running one."), function(text)
                    local sent, send_err = self:busy(_("Sending…"), function()
                        return self.client:post(base .. "/messages", { text = text })
                    end)
                    self:done(sent, send_err, _("Sent."))
                end)
            end,
        },
        { text = _("Refresh"), callback = function() self:showAgent(id) end },
    }
    local state = str(agent.state)
    if state == "running" or state == "waiting" then
        table.insert(buttons, {
            text = _("Stop"),
            callback = function()
                self:confirm(_("Stop this agent's run?"), _("Stop"), function()
                    local stopped, stop_err = self:busy(_("Stopping…"), function() return self.client:post(base .. "/stop") end)
                    self:done(stopped, stop_err, _("Stopped."))
                end)
            end,
        })
    end
    local rows = { buttons }
    if value(agent.questionPending) then
        table.insert(rows, {{ text = _("Answer its question"), callback = function() self:showQuestions(id) end }})
    end
    self:showText(str(agent.title) ~= "" and str(agent.title) or _("Agent"), table.concat(lines, "\n"), rows)
end

--- Where to run it, then what to do.
function Prism:newAgent()
    local data = self:fetch("/v1/machines")
    local dialog
    local buttons = {}
    local function start(target)
        UIManager:close(dialog)
        self:askText(_("What should the agent do?"), _("Request"), function(text)
            local started, err = self:busy(_("Starting an agent…"), function()
                return self.client:post("/v1/agents", { task = "do", target = target, request = text })
            end)
            self:done(started, err, _("The agent started."))
        end)
    end
    table.insert(buttons, {{ text = _("Wherever Prism picks"), callback = function() start("auto") end }})
    for __, machine in ipairs(data and value(data.machines) or {}) do
        if value(machine.t3) and value(machine.reachable) then
            table.insert(buttons, {{ text = str(machine.name), callback = function() start(str(machine.name)) end }})
        end
    end
    table.insert(buttons, {{ text = _("Cancel"), callback = function() UIManager:close(dialog) end }})
    dialog = ButtonDialog:new{ title = _("Start an agent on"), buttons = buttons }
    UIManager:show(dialog)
end

-- Approvals --------------------------------------------------------------

function Prism:showApprovals()
    self:showList(_("Approvals"), function()
        local data, err = self:fetch("/v1/approvals")
        if not data then
            self:failed(err)
            return {}
        end
        local items = {}
        for __, approval in ipairs(value(data.approvals) or {}) do
            table.insert(items, {
                text = str(approval.title),
                mandatory = str(approval.source),
                callback = function() self:showApproval(approval) end,
            })
        end
        if #items == 0 then
            table.insert(items, { text = _("No approvals waiting."), select_enabled = false })
        end
        return items
    end)
end

function Prism:showApproval(approval)
    local lines = {}
    add(lines, nil, approval.summary)
    add(lines, _("From"), approval.source)
    add(lines, _("Asked"), when(approval.requestedAt))
    add(lines, _("Expires"), when(approval.expiresAt))
    for __, detail in ipairs(value(approval.details) or {}) do
        table.insert(lines, "")
        add(lines, nil, str(detail.label) .. ":")
        add(lines, nil, detail.value)
    end
    table.insert(lines, "")
    table.insert(lines, _("Approve or deny it on your phone or a Mac: an approval is signed with the hardware key behind your fingerprint, which this e-reader doesn't have."))
    self:showText(str(approval.title), table.concat(lines, "\n"))
end

-- Machines ---------------------------------------------------------------

function Prism:showMachines()
    self:showList(_("Machines"), function()
        local data, err = self:fetch("/v1/machines")
        if not data then
            self:failed(err)
            return {}
        end
        local metrics = {}
        local m = self.client:get("/v1/machines/metrics")
        for __, host in ipairs(m and value(m.hosts) or {}) do
            metrics[str(host.name)] = host
        end
        local items = {}
        for __, machine in ipairs(value(data.machines) or {}) do
            local name = str(machine.name)
            local host = metrics[name]
            local right = value(machine.reachable) and _("reachable") or _("unreachable")
            if host and value(host.online) then
                local memory = value(host.memory)
                local mem = "–"
                if memory and type(value(memory.total)) == "number" and value(memory.total) > 0
                    and type(value(memory.used)) == "number" then
                    mem = percent(value(memory.used) / value(memory.total))
                end
                right = T(_("CPU %1 · mem %2"), percent(host.cpu), mem)
            end
            table.insert(items, {
                text = name,
                mandatory = right,
                callback = function() self:showMachine(machine, host) end,
            })
        end
        return items
    end)
end

function Prism:showMachine(machine, host)
    local lines = {}
    add(lines, nil, machine.description)
    add(lines, _("T3"), value(machine.t3) and _("yes") or _("no"))
    add(lines, _("Reachable"), value(machine.reachable) and _("yes") or _("no"))
    local open = value(machine.openAlerts) or {}
    add(lines, _("Open alerts"), #open > 0 and tostring(#open) or nil)
    if host then
        add(lines, _("Online"), value(host.online) and _("yes") or T(_("no, last seen %1"), when(host.lastSeen)))
        add(lines, _("System"), str(host.os) .. " " .. str(host.arch))
        add(lines, _("CPU"), percent(host.cpu))
        local battery = value(host.battery)
        if battery then
            add(lines, _("Battery"), percent(battery.level) .. (value(battery.charging) and _(", charging") or ""))
        end
        for __, fs in ipairs(value(host.filesystems) or {}) do
            local total, used = value(fs.total), value(fs.used)
            if type(total) == "number" and total > 0 and type(used) == "number" then
                add(lines, str(fs.mount), percent(used / total))
            end
        end
    end
    self:showText(str(machine.name), table.concat(lines, "\n"))
end

return Prism
