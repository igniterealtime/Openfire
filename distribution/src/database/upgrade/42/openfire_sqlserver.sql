/* Delete a stored adminConsole.CSP.responsevalue that is an exact copy of the default before frame-ancestors */
/* was added to it (OF-2962), so that the current default applies. A customised policy is kept. */
/* The comparison is exact, as some databases ignore trailing spaces or case when they compare strings. */

DELETE FROM ofProperty WHERE name = 'adminConsole.CSP.responsevalue' AND CAST(CAST(propValue AS NVARCHAR(MAX)) AS VARBINARY(MAX)) = CAST(N'default-src ''self''; style-src ''self'' ''unsafe-inline''; script-src ''self'' ''unsafe-inline'' ''unsafe-eval''; base-uri ''self''; form-action ''self''; img-src ''self'' igniterealtime.org;' AS VARBINARY(MAX)) AND DATALENGTH(propValue) = DATALENGTH(N'default-src ''self''; style-src ''self'' ''unsafe-inline''; script-src ''self'' ''unsafe-inline'' ''unsafe-eval''; base-uri ''self''; form-action ''self''; img-src ''self'' igniterealtime.org;');

UPDATE ofVersion SET version = 42 WHERE name = 'openfire';
