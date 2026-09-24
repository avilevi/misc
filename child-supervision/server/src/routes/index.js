'use strict';

const express = require('express');

const router = express.Router();

router.use('/auth', require('./auth'));
router.use('/pairing', require('./pairing'));
router.use('/devices', require('./devices'));
router.use('/locations', require('./locations'));
router.use('/commands', require('./commands'));

module.exports = router;
