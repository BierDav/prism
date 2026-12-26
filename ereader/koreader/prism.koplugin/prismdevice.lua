-- KOReader may reopen the plugin without restarting Lua. Keep the handle
-- for the process so a collection cannot unload the NativeAOT runtime.
local ffi = require("ffi")
ffi.cdef[[
    int prism_start(const char *directory);
    int prism_worked(void);
    int prism_severity(const char *value);
    int prism_percent(double value);
]]

local path = debug.getinfo(1, "S").source:match("^@(.*/)")
local ok, device = pcall(ffi.load, (path or "") .. "libprismdevice.so")
if not ok then
    -- Older firmware without the required libc can still show the inbox.
    require("logger").warn("Prism shared library unavailable", device)
    return false
end

device.prism_start("/var/local/prism")
return device
