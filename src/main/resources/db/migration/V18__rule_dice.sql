ALTER TABLE character_rules
    ADD COLUMN roll_checks jsonb NOT NULL DEFAULT '[]'::jsonb,
    ADD CONSTRAINT character_rules_roll_checks_array CHECK (jsonb_typeof(roll_checks) = 'array');

ALTER TABLE messages
    ADD COLUMN dice_rule_name text,
    ADD COLUMN dice_check_name text,
    ADD COLUMN dice_outcome text,
    ADD CONSTRAINT messages_rule_dice_complete CHECK (
        num_nonnulls(dice_rule_name, dice_check_name, dice_outcome) = 0
        OR (dice_formula IS NOT NULL AND num_nonnulls(dice_rule_name, dice_check_name, dice_outcome) = 3)
    );
