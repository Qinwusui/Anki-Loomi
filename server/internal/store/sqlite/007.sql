-- Old status uploads were not consent for live location. Preserve only unrelated status.
ALTER TABLE partner_presence ADD COLUMN location_mode TEXT NOT NULL DEFAULT 'off'
    CHECK(location_mode IN ('off','city','precise'));
ALTER TABLE partner_presence ADD COLUMN location_revision INTEGER NOT NULL DEFAULT 0;
ALTER TABLE partner_presence ADD COLUMN sampled_at INTEGER NOT NULL DEFAULT 0;
UPDATE partner_presence SET latitude=NULL,longitude=NULL,location_accuracy=0,city='',
    fuzzy_distance_only=1,weather_summary='',temp_c=0,geofence_label='';
CREATE INDEX presence_expiry ON partner_presence(sampled_at) WHERE sampled_at>0;
PRAGMA user_version = 7;
