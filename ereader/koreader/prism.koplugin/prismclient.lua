--[[--
The e-reader's Prism API: prism-ereader on loopback (ereader/src), which
answers from the device's own replica of Prism's database.

    local PrismClient = require("prismclient")
    local client = PrismClient:new{}
    local data, err = client:get("/v1/alerts")

Every call answers `data, err, status`: `data` is the decoded JSON of a 2xx
answer, else nil and `err` the text to show the owner (the API's "error",
which docs/prism-api.md writes for the owner and calls safe to show).
A `202` answers `data` with `data.pending` set: the workers will run it once
they are reachable.
--]]

local JSON = require("json")
local http = require("socket.http")
local ltn12 = require("ltn12")
local socket = require("socket")
local socketutil = require("socketutil")

local PrismClient = {
    url = "http://127.0.0.1:7413",
    -- Actions wait up to 20 s for the leader (prism-ereader's wait_seconds).
    block_timeout = 30,
    total_timeout = 45,
}

function PrismClient:new(o)
    o = o or {}
    setmetatable(o, self)
    self.__index = self
    return o
end

--- Percent-encodes one path segment (agent and question IDs hold ":" and "/").
function PrismClient.segment(text)
    return (tostring(text):gsub("[^%w%-%._~]", function(c)
        return string.format("%%%02X", c:byte())
    end))
end

--- A fresh request ID per tap (docs/prism-api.md, Conventions).
function PrismClient.requestId()
    local f = io.open("/dev/urandom", "rb")
    local bytes = f and f:read(16)
    if f then f:close() end
    if not bytes or #bytes ~= 16 then
        -- No /dev/urandom: time and the Lua RNG, still unique per tap.
        math.randomseed(os.time() + math.floor(os.clock() * 1000000))
        bytes = string.char(math.random(0, 255), math.random(0, 255), math.random(0, 255), math.random(0, 255))
            .. tostring(os.time()) .. tostring(os.clock())
    end
    return "ereader-" .. (bytes:gsub(".", function(c) return string.format("%02x", c:byte()) end))
end

--- JSON null decodes to a function in KOReader's json; this makes it nil.
function PrismClient.value(v)
    if type(v) == "function" then return nil end
    return v
end

function PrismClient:call(method, path, body)
    local sink = {}
    local payload = body and JSON.encode(body) or nil
    local headers = {
        ["Accept"] = "application/json",
        -- prism-ereader refuses requests without it (a web page can't send it).
        ["X-Prism-Client"] = "koreader",
    }
    if payload then
        headers["Content-Type"] = "application/json"
        headers["Content-Length"] = tostring(#payload)
    end
    socketutil:set_timeout(self.block_timeout, self.total_timeout)
    local code, _, status = socket.skip(1, http.request{
        url = self.url .. path,
        method = method,
        headers = headers,
        source = payload and ltn12.source.string(payload) or nil,
        sink = ltn12.sink.table(sink),
    })
    socketutil:reset_timeout()
    if type(code) ~= "number" then
        return nil, "Prism isn't running on this e-reader (" .. tostring(status or code) .. ")", nil
    end
    local text = table.concat(sink)
    local ok, decoded = pcall(JSON.decode, text)
    if not ok or type(decoded) ~= "table" then
        return nil, "Prism answered " .. code .. " without JSON", code
    end
    if code >= 200 and code < 300 then
        if code == 202 then decoded.pending = true end
        return decoded, nil, code
    end
    local err = PrismClient.value(decoded.error)
    return nil, type(err) == "string" and err or ("Prism answered " .. code), code
end

function PrismClient:get(path)
    return self:call("GET", path)
end

function PrismClient:post(path, body)
    body = body or {}
    body.requestId = body.requestId or PrismClient.requestId()
    return self:call("POST", path, body)
end

return PrismClient
